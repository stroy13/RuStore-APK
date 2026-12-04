package ru.rustoredl;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Debug;
import android.os.Process;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import android.util.Base64;

/**
 * Самозащита приложения:
 *  1) проверка собственной подписи (APK не пересобран чужим ключом);
 *  2) TLS-pinning — соединения только с серверами RuStore (SPKI-пины);
 *  3) детект root / Xposed / Frida;
 *  4) анти-отладка (watchdog убивает процесс при подключении отладчика).
 */
public final class SecurityUtil {

    // ---- SPKI-пины (SHA-256, base64) сертификатов *.rustore.ru ----
    private static final String[] TLS_PINS = {
            "xPZ60xFS0KfUtEAahP4IevLdlOUNCVXRfH1dMzPp5BE=", // leaf: *.rustore.ru
            "rk2I2etvSahZka3FPKyvABNS0NJaDCduKDeQ5Vvg/Xs=", // intermediate: HARICA
            "aTyaprJFs7AmFjd1CGPq22wkihblLW9LyQyGu/MtcEI=", // root: HARICA
            "BEeqSxjEi56NsW6RgJKG3Sfv1qULqA0whOuecLqOHco=", // Russian Trusted Sub CA (legacy)
            "N7la4XONxMaWYRRHFWaf25yT562zNjQi3rYcDzrPZcE=", // Russian Trusted Sub CA (2024)
            "ArgiDAcHKNt3HZrFnlRSHE7drSGng7smz98ZwdsPrjc=", // Russian Trusted Root CA
    };

    // Сертификаты Минцифры (Russian Trusted Root CA + Sub CAs)
    private static final String RUSSIAN_CA_PEM =
            "-----BEGIN CERTIFICATE-----\n" +
            "MIIFwjCCA6qgAwIBAgICEAAwDQYJKoZIhvcNAQELBQAwcDELMAkGA1UEBhMCUlUx\n" +
            "PzA9BgNVBAoMNlRoZSBNaW5pc3RyeSBvZiBEaWdpdGFsIERldmVsb3BtZW50IGFu\n" +
            "ZCBDb21tdW5pY2F0aW9uczEgMB4GA1UEAwwXUnVzc2lhbiBUcnVzdGVkIFJvb3Qg\n" +
            "Q0EwHhcNMjIwMzAxMjEwNDE1WhcNMzIwMjI3MjEwNDE1WjBwMQswCQYDVQQGEwJS\n" +
            "VTE/MD0GA1UECgw2VGhlIE1pbmlzdHJ5IG9mIERpZ2l0YWwgRGV2ZWxvcG1lbnQg\n" +
            "YW5kIENvbW11bmljYXRpb25zMSAwHgYDVQQDDBdSdXNzaWFuIFRydXN0ZWQgUm9v\n" +
            "dCBDQTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAMfFOZ8pUAL3+r2n\n" +
            "qqE0Zp52selXsKGFYoG0GM5bwz1bSFtCt+AZQMhkWQheI3poZAToYJu69pHLKS6Q\n" +
            "XBiwBC1cvzYmUYKMYZC7jE5YhEU2bSL0mX7NaMxMDmH2/NwuOVRj8OImVa5s1F4U\n" +
            "zn4Kv3PFlDBjjSjXKVY9kmjUBsXQrIHeaqmUIsPIlNWUnimXS0I0abExqkbdrXbX\n" +
            "YwCOXhOO2pDUx3ckmJlCMUGacUTnylyQW2VsJIyIGA8V0xzdaeUXg0VZ6ZmNUr5Y\n" +
            "Ber/EAOLPb8NYpsAhJe2mXjMB/J9HNsoFMBFJ0lLOT/+dQvjbdRZoOT8eqJpWnVD\n" +
            "U+QL/qEZnz57N88OWM3rabJkRNdU/Z7x5SFIM9FrqtN8xewsiBWBI0K6XFuOBOTD\n" +
            "4V08o4TzJ8+Ccq5XlCUW2L48pZNCYuBDfBh7FxkB7qDgGDiaftEkZZfApRg2E+M9\n" +
            "G8wkNKTPLDc4wH0FDTijhgxR3Y4PiS1HL2Zhw7bD3CbslmEGgfnnZojNkJtcLeBH\n" +
            "BLa52/dSwNU4WWLubaYSiAmA9IUMX1/RpfpxOxd4Ykmhz97oFbUaDJFipIggx5sX\n" +
            "ePAlkTdWnv+RWBxlJwMQ25oEHmRguNYf4Zr/Rxr9cS93Y+mdXIZaBEE0KS2iLRqa\n" +
            "OiWBki9IMQU4phqPOBAaG7A+eP8PAgMBAAGjZjBkMB0GA1UdDgQWBBTh0YHlzlpf\n" +
            "BKrS6badZrHF+qwshzAfBgNVHSMEGDAWgBTh0YHlzlpfBKrS6badZrHF+qwshzAS\n" +
            "BgNVHRMBAf8ECDAGAQH/AgEEMA4GA1UdDwEB/wQEAwIBhjANBgkqhkiG9w0BAQsF\n" +
            "AAOCAgEAALIY1wkilt/urfEVM5vKzr6utOeDWCUczmWX/RX4ljpRdgF+5fAIS4vH\n" +
            "tmXkqpSCOVeWUrJV9QvZn6L227ZwuE15cWi8DCDal3Ue90WgAJJZMfTshN4OI8cq\n" +
            "W9E4EG9wglbEtMnObHlms8F3CHmrw3k6KmUkWGoa+/ENmcVl68u/cMRl1JbW2bM+\n" +
            "/3A+SAg2c6iPDlehczKx2oa95QW0SkPPWGuNA/CE8CpyANIhu9XFrj3RQ3EqeRcS\n" +
            "AQQod1RNuHpfETLU/A2gMmvn/w/sx7TB3W5BPs6rprOA37tutPq9u6FTZOcG1Oqj\n" +
            "C/B7yTqgI7rbyvox7DEXoX7rIiEqyNNUguTk/u3SZ4VXE2kmxdmSh3TQvybfbnXV\n" +
            "4JbCZVaqiZraqc7oZMnRoWrXRG3ztbnbes/9qhRGI7PqXqeKJBztxRTEVj8ONs1d\n" +
            "WN5szTwaPIvhkhO3CO5ErU2rVdUr89wKpNXbBODFKRtgxUT70YpmJ46VVaqdAhOZ\n" +
            "D9EUUn4YaeLaS8AjSF/h7UkjOibNc4qVDiPP+rkehFWM66PVnP1Msh93tc+taIfC\n" +
            "EYVMxjh8zNbFuoc7fzvvrFILLe7ifvEIUqSVIC/AzplM/Jxw7buXFeGP1qVCBEHq\n" +
            "391d/9RAfaZ12zkwFsl+IKwE/OZxW8AHa9i1p4GO0YSNuczzEm4=\n" +
            "-----END CERTIFICATE-----\n" +
            "-----BEGIN CERTIFICATE-----\n" +
            "MIIHQjCCBSqgAwIBAgICEAIwDQYJKoZIhvcNAQELBQAwcDELMAkGA1UEBhMCUlUx\n" +
            "PzA9BgNVBAoMNlRoZSBNaW5pc3RyeSBvZiBEaWdpdGFsIERldmVsb3BtZW50IGFu\n" +
            "ZCBDb21tdW5pY2F0aW9uczEgMB4GA1UEAwwXUnVzc2lhbiBUcnVzdGVkIFJvb3Qg\n" +
            "Q0EwHhcNMjIwMzAyMTEyNTE5WhcNMjcwMzA2MTEyNTE5WjBvMQswCQYDVQQGEwJS\n" +
            "VTE/MD0GA1UECgw2VGhlIE1pbmlzdHJ5IG9mIERpZ2l0YWwgRGV2ZWxvcG1lbnQg\n" +
            "YW5kIENvbW11bmljYXRpb25zMR8wHQYDVQQDDBZSdXNzaWFuIFRydXN0ZWQgU3Vi\n" +
            "IENBMIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEA9YPqBKOk19NFymrE\n" +
            "wehzrhBEgT2atLezpduB24mQ7CiOa/HVpFCDRZzdxqlh8drku408/tTmWzlNH/br\n" +
            "HuQhZ/miWKOf35lpKzjyBd6TPM23uAfJvEOQ2/dnKGGJbsUo1/udKSvxQwVHpVv3\n" +
            "S80OlluKfhWPDEXQpgyFqIzPoxIQTLZ0deirZwMVHarZ5u8HqHetRuAtmO2ZDGQn\n" +
            "vVOJYAjls+Hiueq7Lj7Oce7CQsTwVZeP+XQx28PAaEZ3y6sQEt6rL06ddpSdoTMp\n" +
            "BnCqTbxW+eWMyjkIn6t9GBtUV45yB1EkHNnj2Ex4GwCiN9T84QQjKSr+8f0psGrZ\n" +
            "vPbCbQAwNFJjisLixnjlGPLKa5vOmNwIh/LAyUW5DjpkCx004LPDuqPpFsKXNKpa\n" +
            "L2Dm6uc0x4Jo5m+gUTVORB6hOSzWnWDj2GWfomLzzyjG81DRGFBpco/O93zecsIN\n" +
            "3SL2Ysjpq1zdoS01CMYxie//9zWvYwzI25/OZigtnpCIrcd2j1Y6dMUFQAzAtHE+\n" +
            "qsXflSL8HIS+IJEFIQobLlYhHkoE3avgNx5jlu+OLYe0dF0Ykx1PGNjbwqvTX37R\n" +
            "Cn32NMjlotW2QcGEZhDKj+3urZizp5xdTPZitA+aEjZM/Ni71VOdiOP0igbw6asZ\n" +
            "2fxdozZ1TnSSYNYvNATwthNmZysCAwEAAaOCAeUwggHhMBIGA1UdEwEB/wQIMAYB\n" +
            "Af8CAQAwDgYDVR0PAQH/BAQDAgGGMB0GA1UdDgQWBBTR4XENCy2BTm6KSo9MI7NM\n" +
            "XqtpCzAfBgNVHSMEGDAWgBTh0YHlzlpfBKrS6badZrHF+qwshzCBxwYIKwYBBQUH\n" +
            "AQEEgbowgbcwOwYIKwYBBQUHMAKGL2h0dHA6Ly9yb3N0ZWxlY29tLnJ1L2NkcC9y\n" +
            "b290Y2Ffc3NsX3JzYTIwMjIuY3J0MDsGCCsGAQUFBzAChi9odHRwOi8vY29tcGFu\n" +
            "eS5ydC5ydS9jZHAvcm9vdGNhX3NzbF9yc2EyMDIyLmNydDA7BggrBgEFBQcwAoYv\n" +
            "aHR0cDovL3JlZXN0ci1wa2kucnUvY2RwL3Jvb3RjYV9zc2xfcnNhMjAyMi5jcnQw\n" +
            "gbAGA1UdHwSBqDCBpTA1oDOgMYYvaHR0cDovL3Jvc3RlbGVjb20ucnUvY2RwL3Jv\n" +
            "b3RjYV9zc2xfcnNhMjAyMi5jcmwwNaAzoDGGL2h0dHA6Ly9jb21wYW55LnJ0LnJ1\n" +
            "L2NkcC9yb290Y2Ffc3NsX3JzYTIwMjIuY3JsMDWgM6Axhi9odHRwOi8vcmVlc3Ry\n" +
            "LXBraS5ydS9jZHAvcm9vdGNhX3NzbF9yc2EyMDIyLmNybDANBgkqhkiG9w0BAQsF\n" +
            "AAOCAgEARBVzZls79AdiSCpar15dA5Hr/rrT4WbrOfzlpI+xrLeRPrUG6eUWIW4v\n" +
            "Sui1yx3iqGLCjPcKb+HOTwoRMbI6ytP/ndp3TlYua2advYBEhSvjs+4vDZNwXr/D\n" +
            "anbwIWdurZmViQRBDFebpkvnIvru/RpWud/5r624Wp8voZMRtj/cm6aI9LtvBfT9\n" +
            "cfzhOaexI/99c14dyiuk1+6QhdwKaCRTc1mdfNQmnfWNRbfWhWBlK3h4GGE9JK33\n" +
            "Gk8ZS8DMrkdAh0xby4xAQ/mSWAfWrBmfzlOqGyoB1U47WTOeqNbWkkoAP2ys94+s\n" +
            "Jg4NTkiDVtXRF6nr6fYi0bSOvOFg0IQrMXO2Y8gyg9ARdPJwKtvWX8VPADCYMiWH\n" +
            "h4n8bZokIrImVKLDQKHY4jCsND2HHdJfnrdL2YJw1qFskNO4cSNmZydw0Wkgjv9k\n" +
            "F+KxqrDKlB8MZu2Hclph6v/CZ0fQ9YuE8/lsHZ0Qc2HyiSMnvjgK5fDc3TD4fa8F\n" +
            "E8gMNurM+kV8PT8LNIM+4Zs+LKEV8nqRWBaxkIVJGekkVKO8xDBOG/aN62AZKHOe\n" +
            "GcyIdu7yNMMRihGVZCYr8rYiJoKiOzDqOkPkLOPdhtVlgnhowzHDxMHND/E2WA5p\n" +
            "ZHuNM/m0TXt2wTTPL7JH2YC0gPz/BvvSzjksgzU5rLbRyUKQkgU=\n" +
            "-----END CERTIFICATE-----\n" +
            "-----BEGIN CERTIFICATE-----\n" +
            "MIIG6DCCBNCgAwIBAgICEAUwDQYJKoZIhvcNAQELBQAwcDELMAkGA1UEBhMCUlUx\n" +
            "PzA9BgNVBAoMNlRoZSBNaW5pc3RyeSBvZiBEaWdpdGFsIERldmVsb3BtZW50IGFu\n" +
            "ZCBDb21tdW5pY2F0aW9uczEgMB4GA1UEAwwXUnVzc2lhbiBUcnVzdGVkIFJvb3Qg\n" +
            "Q0EwHhcNMjQwNzE1MTI1MDQxWhcNMjkwNzE5MTI1MDQxWjBvMQswCQYDVQQGEwJS\n" +
            "VTE/MD0GA1UECgw2VGhlIE1pbmlzdHJ5IG9mIERpZ2l0YWwgRGV2ZWxvcG1lbnQg\n" +
            "YW5kIENvbW11bmljYXRpb25zMR8wHQYDVQQDDBZSdXNzaWFuIFRydXN0ZWQgU3Vi\n" +
            "IENBMIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEA1j0rkZECOt1S8o7I\n" +
            "JY+4YKAxuEa5xaHKHXT2EpkuC/0krqMOjUy2oPIRNgR5g8X0Jl6jamxeGLc4Q1tf\n" +
            "ju6or9oSRYThIUhRsFDQNBiBBEXoBgWxTfiKB2eyT97+pz5TBtBiRCPaLGRHYLRb\n" +
            "9Jz2HkJlxbtNPjtDrF5DPHym+mZ1M1z3hIQYAqJwLpsEBnsw/VxWMlxqHoeewd0h\n" +
            "uJMd71KQ5vOKlz7KrIZ6EobNNa6wItuvsfj3kYCK7O78uLHGXXFxdr8Hae9lMUmC\n" +
            "8F7AFwa+bO1LRlTlqW7rE3rLf+jj70N01N8T3o22v14YBaFBWQWncAVYD2JuL3tH\n" +
            "252+kdNOERf1fLbLRigJAbd+hOhWYlNf963TFDgnNPliHNIW72SygVBnI2V3JwO1\n" +
            "dp1hVKpK/zt8ziGdHW4gmOLTsH50YKdR4jNqUgQv4wASlKn9OpN6zHYc5G8h86fY\n" +
            "BM+zxE5ikGI+I/vIqBuI0eaDU92AWN/YjFLpu8tMu9kLRSCf1vug6FIfDPWVo7iP\n" +
            "ac/SI2v8jnnpaW7ph/Pz3WkzaG7ZZJsfFs+8dploWc6LOoDtbFBhMdGMxu024msC\n" +
            "0PSjZb5ODXPIaO2NsA7fMiAtZcoK6anTUJh4zOP/stA9qsJGNxdrEmiPXSmBZY/N\n" +
            "Y0wkZgZ6JTDhw7038bPvctkblJkCAwEAAaOCAYswggGHMB0GA1UdDgQWBBR3Pdk5\n" +
            "r0K93FvKduru/c4+YSkwXzAfBgNVHSMEGDAWgBTh0YHlzlpfBKrS6badZrHF+qws\n" +
            "hzAOBgNVHQ8BAf8EBAMCAYYwEgYDVR0TAQH/BAgwBgEB/wIBADCBmAYIKwYBBQUH\n" +
            "AQEEgYswgYgwQAYIKwYBBQUHMAKGNGh0dHA6Ly9udWMtY2RwLnZvc2tob2QucnUv\n" +
            "Y2RwL3Jvb3RjYV9zc2xfcnNhMjAyMi5jcnQwRAYIKwYBBQUHMAKGOGh0dHA6Ly9u\n" +
            "dWMtY2RwLmRpZ2l0YWwuZ292LnJ1L2NkcC9yb290Y2Ffc3NsX3JzYTIwMjIuY3J0\n" +
            "MIGFBgNVHR8EfjB8MDqgOKA2hjRodHRwOi8vbnVjLWNkcC52b3NraG9kLnJ1L2Nk\n" +
            "cC9yb290Y2Ffc3NsX3JzYTIwMjIuY3JsMD6gPKA6hjhodHRwOi8vbnVjLWNkcC5k\n" +
            "aWdpdGFsLmdvdi5ydS9jZHAvcm9vdGNhX3NzbF9yc2EyMDIyLmNybDANBgkqhkiG\n" +
            "9w0BAQsFAAOCAgEAmsINXtQ7wwUWvIeOr80MdJS/5G4xhyZOVEmeUorThquT672y\n" +
            "cCg3XCxc4fwbiZqSSbBqntQ7RtiTAKMYMvBageKoVHbzz+R4jX01tKcTx8cDePrz\n" +
            "dJ73bLNUorE7RU9QsW4KyiUeRmjMDV23AUlEvuQFTwgkHXvbac1BBdPn9CrssQuF\n" +
            "5EGohZKcQPFiAAc4SHbRNhlr7uAwgpc/erzI9EAcvA6BVAXcVKoeGpV01uexUgZ6\n" +
            "St5RP9UmDWNA7T4yVXWJ233N0Q8bl+6AswINQ3PosPu6yQQHQjr65YS06epK+AeI\n" +
            "6j+oGR4xI7EhTQhQvaobnGmX/8QQ7XDRYCP2HXYxiffnn/CfZ/BVyKLYeY1ZipjE\n" +
            "nzqdQIC2+Q3WtY8jsVRQMP38WFRmtsIt5snehnPTs5bKGVIcYzj3o3Ex/K7agEz0\n" +
            "zAJ0JR5ivXZOvNkT0g9x1v+S1IkU3e/nX1a+tpRquMtnHX0L2lXArNHUbaOO9EJt\n" +
            "d57WaIpofV5cVhhwShOgAuBc9UMJF3/n4t4RKiPxtsK8P67gcmphMhslj7AMYrYM\n" +
            "ej2NvQZY4m3ub3CPC/PrTjDONvb+8g5xrKtxBjYqC74HSB4dg9G3WimSDUuP2Su6\n" +
            "G2y2TUeyJuCvCLz289VoO0vg7cNdMobE3KCqAiiNhN2VBFxHAUKmUoRcRdw=\n" +
            "-----END CERTIFICATE-----\n";

    public static boolean rooted = false;
    private static SSLSocketFactory sFactory;

    private SecurityUtil() {}

    // ---------------------------------------------------------- подпись APK

    /** true — подпись APK совпадает с ожидаемой (задаётся res/values/security.xml при сборке). */
    public static boolean signatureOk(Context c) {
        try {
            String expected = c.getString(R.string.cert_sha256);
            // "SKIP" = сборка с NO_SIG_CHECK=1: проверка отключена владельцем приложения
            if ("SKIP".equalsIgnoreCase(expected.trim())) return true;
            PackageManager pm = c.getPackageManager();
            String pkg = c.getPackageName();
            byte[] cert;
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                if (pi.signingInfo == null) return false;
                android.content.pm.Signature[] sigs = pi.signingInfo.hasMultipleSigners()
                        ? pi.signingInfo.getSigningCertificateHistory()
                        : pi.signingInfo.getApkContentsSigners();
                if (sigs == null || sigs.length == 0) return false;
                cert = sigs[0].toByteArray();
            } else {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                if (pi.signatures == null || pi.signatures.length == 0) return false;
                cert = pi.signatures[0].toByteArray();
            }
            byte[] d = MessageDigest.getInstance("SHA-256").digest(cert);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString().equalsIgnoreCase(expected);
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------- окружение

    /** Возвращает true, если найдены инструменты модификации (Xposed/Frida). Root — только флаг. */
    public static boolean hookedEnvironment(Context c) {
        String[] rootPaths = {
                "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/sd/xbin/su",
                "/system/app/Superuser.apk", "/data/adb/magisk", "/sbin/.magisk",
        };
        for (String p : rootPaths) if (new File(p).exists()) rooted = true;
        String tags = android.os.Build.TAGS;
        if (tags != null && tags.contains("test-keys")) rooted = true;

        boolean hooked = new File("/system/framework/XposedBridge.jar").exists()
                || new File("/data/local/tmp/re.frida.server").exists()
                || new File("/data/local/tmp/frida-server").exists()
                || new File("/data/local/tmp/frida_gadget").exists()
                || classExists("de.robv.android.xposed.XposedBridge")
                || classExists("de.robv.android.xposed.XposedHelpers");
        return hooked;
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------- анти-отладка

    /** Фоновый поток: при подключении отладчика процесс завершается. */
    public static void startWatchdog() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
                        Process.killProcess(Process.myPid());
                        System.exit(10);
                    }
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {}
            }
        }, "sec-watchdog");
        t.setDaemon(true);
        t.start();
    }

    static void fatal(Context c, String msg) {
        Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
        Process.killProcess(Process.myPid());
    }

    // ---------------------------------------------------------- TLS-pinning


    private static KeyStore getRussianCaKeyStore() throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs = cf.generateCertificates(
                new ByteArrayInputStream(RUSSIAN_CA_PEM.getBytes(StandardCharsets.UTF_8)));
        int idx = 0;
        for (Certificate cert : certs) {
            ks.setCertificateEntry("ru_ca_" + (++idx), cert);
        }
        return ks;
    }

    /**
     * Доверенный менеджер для хостов RuStore (*.rustore.ru):
     *  1) проверяет SPKI-пин в цепочке (leaf, intermediate или root);
     *  2) выполняет полную валидацию цепочки PKIX через системные CA (HARICA)
     *     либо через доверенный корневой сертификат Минцифры (Russian Trusted Root CA).
     * Для хостов, отличных от RuStore, используется исключительно системное доверие.
     */
    private static X509ExtendedTrustManager pinnedManager() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((java.security.KeyStore) null); // системные корневые CA
        final X509TrustManager systemBase = (X509TrustManager) tmf.getTrustManagers()[0];
        final X509ExtendedTrustManager systemExt = systemBase instanceof X509ExtendedTrustManager
                ? (X509ExtendedTrustManager) systemBase : null;

        TrustManagerFactory ruTmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        ruTmf.init(getRussianCaKeyStore());
        final X509TrustManager ruBase = (X509TrustManager) ruTmf.getTrustManagers()[0];
        final X509ExtendedTrustManager ruExt = ruBase instanceof X509ExtendedTrustManager
                ? (X509ExtendedTrustManager) ruBase : null;

        return new X509ExtendedTrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                systemBase.checkClientTrusted(chain, auth);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String auth, Socket socket)
                    throws CertificateException {
                if (systemExt != null) systemExt.checkClientTrusted(chain, auth, socket);
                else systemBase.checkClientTrusted(chain, auth);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String auth, SSLEngine engine)
                    throws CertificateException {
                if (systemExt != null) systemExt.checkClientTrusted(chain, auth, engine);
                else systemBase.checkClientTrusted(chain, auth);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (!pinMatch(chain)) {
                    throw new CertificateException("RuStore TLS pin mismatch");
                }
                try {
                    systemBase.checkServerTrusted(chain, auth);
                } catch (CertificateException e) {
                    ruBase.checkServerTrusted(chain, auth);
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String auth, Socket socket)
                    throws CertificateException {
                String host = peerHost(socket);
                if (host != null && !isRustoreHost(host)) {
                    if (systemExt != null) systemExt.checkServerTrusted(chain, auth, socket);
                    else systemBase.checkServerTrusted(chain, auth);
                    return;
                }
                if (!pinMatch(chain)) {
                    throw new CertificateException("RuStore TLS pin mismatch for socket host: " + host);
                }
                try {
                    if (systemExt != null) systemExt.checkServerTrusted(chain, auth, socket);
                    else systemBase.checkServerTrusted(chain, auth);
                } catch (CertificateException e) {
                    if (ruExt != null) ruExt.checkServerTrusted(chain, auth, socket);
                    else ruBase.checkServerTrusted(chain, auth);
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String auth, SSLEngine engine)
                    throws CertificateException {
                String host = engine == null ? null : engine.getPeerHost();
                if (host != null && !isRustoreHost(host)) {
                    if (systemExt != null) systemExt.checkServerTrusted(chain, auth, engine);
                    else systemBase.checkServerTrusted(chain, auth);
                    return;
                }
                if (!pinMatch(chain)) {
                    throw new CertificateException("RuStore TLS pin mismatch for engine host: " + host);
                }
                try {
                    if (systemExt != null) systemExt.checkServerTrusted(chain, auth, engine);
                    else systemBase.checkServerTrusted(chain, auth);
                } catch (CertificateException e) {
                    if (ruExt != null) ruExt.checkServerTrusted(chain, auth, engine);
                    else ruBase.checkServerTrusted(chain, auth);
                }
            }

            /** Required by Android Network Security Config for hostname-aware TLS validation.
             * X509TrustManagerExtensions discovers this overload reflectively. */
            public List<X509Certificate> checkServerTrusted(X509Certificate[] chain, String auth, String host)
                    throws CertificateException {
                if (host != null && !isRustoreHost(host)) {
                    return new android.net.http.X509TrustManagerExtensions(systemBase)
                            .checkServerTrusted(chain, auth, host);
                }
                if (!pinMatch(chain)) {
                    throw new CertificateException("RuStore TLS pin mismatch for host: " + host);
                }
                try {
                    return new android.net.http.X509TrustManagerExtensions(systemBase)
                            .checkServerTrusted(chain, auth, host);
                } catch (CertificateException e) {
                    return new android.net.http.X509TrustManagerExtensions(ruBase)
                            .checkServerTrusted(chain, auth, host);
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                X509Certificate[] s = systemBase.getAcceptedIssuers();
                X509Certificate[] r = ruBase.getAcceptedIssuers();
                if (s == null || s.length == 0) return r == null ? new X509Certificate[0] : r;
                if (r == null || r.length == 0) return s;
                X509Certificate[] combined = Arrays.copyOf(s, s.length + r.length);
                System.arraycopy(r, 0, combined, s.length, r.length);
                return combined;
            }
        };
    }

    private static boolean isRustoreHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase(java.util.Locale.ROOT);
        return host.equals("rustore.ru") || host.endsWith(".rustore.ru");
    }

    private static String peerHost(Socket socket) {
        if (socket instanceof javax.net.ssl.SSLSocket) {
            javax.net.ssl.SSLSession session = ((javax.net.ssl.SSLSocket) socket).getHandshakeSession();
            if (session != null) return session.getPeerHost();
        }
        return null;
    }

    /** Accept a chain when any certificate SPKI is pinned (leaf, intermediate, or root). */
    private static boolean pinMatch(X509Certificate[] chain) {
        if (chain == null) return false;
        for (X509Certificate cert : chain) {
            if (cert == null) continue;
            try {
                // publicKey.getEncoded() для X.509 = SubjectPublicKeyInfo (DER)
                byte[] spki = cert.getPublicKey().getEncoded();
                String h = Base64.encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(spki), Base64.NO_WRAP);
                for (String p : TLS_PINS) if (p.equals(h)) return true;
            } catch (Exception ignore) {}
        }
        return false;
    }

    private static SSLSocketFactory factory() throws Exception {
        if (sFactory != null) return sFactory;
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new X509TrustManager[]{pinnedManager()}, null);
        sFactory = ctx.getSocketFactory();
        return sFactory;
    }

    /** Навешивает пиннинг на HttpsURLConnection — только для серверов RuStore.
     *  Остальные хосты (например, собственный сервер обновлений) идут с обычной
     *  системной проверкой сертификата: их пины нам неизвестны. */
    public static void applyTo(java.net.HttpURLConnection c) {
        if (!(c instanceof HttpsURLConnection)) return;
        String h = c.getURL().getHost();
        if (!isRustoreHost(h)) return; // системное доверие по умолчанию
        try {
            ((HttpsURLConnection) c).setSSLSocketFactory(factory());
        } catch (Exception ignore) {
            // без фабрики соединение будет использовать системную проверку
        }
    }
}
