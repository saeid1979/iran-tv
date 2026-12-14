package tv.javid.app;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** بررسی توکن مجوز (امضای ECDSA P-256) بدون نیاز به اینترنت. فرمت: base64url("v1|KEY|DEVICE|tokenExp|licExp").base64url(امضا) */
public final class LicenseVerifier {
    private LicenseVerifier() {}

    /** اگر معتبر باشد زمان انقضای توکن (میلی‌ثانیه)، وگرنه 0 را برمی‌گرداند. */
    public static long verify(String token, String pubKeyB64Url, String deviceId, long nowMs) {
        try {
            if (token == null || pubKeyB64Url == null || pubKeyB64Url.isEmpty()) return 0;
            int dot = token.indexOf('.');
            if (dot < 1) return 0;
            String p = token.substring(0, dot);
            byte[] sig = Base64.getUrlDecoder().decode(token.substring(dot + 1));
            if (sig.length != 64) return 0;
            PublicKey pk = KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(Base64.getUrlDecoder().decode(pubKeyB64Url)));
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(pk);
            s.update(p.getBytes(StandardCharsets.US_ASCII));
            if (!s.verify(toDer(sig))) return 0;
            String[] f = new String(Base64.getUrlDecoder().decode(p), StandardCharsets.UTF_8).split("\\|");
            if (f.length != 5 || !"v1".equals(f[0])) return 0;
            if (!f[2].equals(deviceId)) return 0;
            long e = Long.parseLong(f[3]);
            long l = Long.parseLong(f[4]);
            if (nowMs > e || nowMs > l) return 0;
            return e;
        } catch (Exception ex) {
            return 0;
        }
    }

    /** WebCrypto امضا را به شکل r||s می‌دهد؛ جاوا DER می‌خواهد. */
    static byte[] toDer(byte[] raw) {
        byte[] r = intBytes(raw, 0, 32);
        byte[] s = intBytes(raw, 32, 32);
        int len = 2 + r.length + 2 + s.length;
        byte[] out = new byte[2 + len];
        int i = 0;
        out[i++] = 0x30;
        out[i++] = (byte) len;
        out[i++] = 0x02;
        out[i++] = (byte) r.length;
        System.arraycopy(r, 0, out, i, r.length);
        i += r.length;
        out[i++] = 0x02;
        out[i++] = (byte) s.length;
        System.arraycopy(s, 0, out, i, s.length);
        return out;
    }

    private static byte[] intBytes(byte[] a, int off, int n) {
        int start = off;
        while (start < off + n - 1 && a[start] == 0) start++;
        int len = off + n - start;
        boolean pad = (a[start] & 0x80) != 0;
        byte[] r = new byte[len + (pad ? 1 : 0)];
        System.arraycopy(a, start, r, pad ? 1 : 0, len);
        return r;
    }
}
