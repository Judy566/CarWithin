package com.example.carwithin;

/** Name families suggest a protocol; the P2P controller still verifies the full selected identity. */
public final class DeviceCatalog {
    private DeviceCatalog() {}
    public static boolean ninebotCandidate(String name) {
        return name!=null && name.matches("DIRECT-9c4h[A-Za-z0-9]{4,16}");
    }
    public static boolean zeehoCandidate(String name) {
        return name!=null && name.matches("ZEEHO-[A-Fa-f0-9]{6}");
    }
    public static boolean tailingCandidate(String name) {
        return name!=null && name.matches("TL-DASH-[A-Fa-f0-9]{6}");
    }
    /** 春风仪表热点名（HUName）形如 CFMOTO-xxxxxx；安卓端走 Wi-Fi 加入热点，不用 Wi-Fi Direct 扫描。 */
    public static boolean cfmotoCandidate(String name) {
        return name!=null && name.matches("CFMOTO-[A-Za-z0-9]{4,12}");
    }
}
