package ru.llazyrin.goblinvpn.model;

import java.io.Serializable;

public class VpnServer implements Serializable {
    private String rawUri;
    private String host;
    private int port;
    private String flag;
    private String country;
    private String remark;
    private int pingMs;
    private boolean pingMeasured = false;
    private boolean isAlive;
    private String sni;
    private String security;
    private boolean isCommunityTop;
    private double communityScore;
    private String communityBadge;
    private int mobileTier = 0; // 1 = High probability (~15), 2 = Medium (~10), 3 = Low (~5)
    private String transport;
    private String flow;
    private transient boolean provenOnWifi;
    private transient boolean provenOnCellular;
    private transient long provenLastSuccessMs;

    public VpnServer(String rawUri, String host, int port, String flag, String country, String remark, int pingMs) {
        this.rawUri = rawUri;
        this.host = host;
        this.port = port;
        this.flag = flag != null ? flag : "🌐";
        this.country = country != null ? country : "Сервер";
        this.remark = remark != null ? remark : (this.flag + " " + this.country);
        this.pingMs = pingMs;
        this.isAlive = true;
        parseQueryParams();
    }

    public VpnServer(String rawUri, String host, int port, String flag, String country, String remark, int pingMs, String sni, String security) {
        this(rawUri, host, port, flag, country, remark, pingMs);
        if (sni != null && !sni.trim().isEmpty()) this.sni = sni.trim();
        if (security != null && !security.trim().isEmpty()) this.security = security.trim();
    }

    public VpnServer(String rawUri, String host, int port, String flag, String country, String remark, int pingMs, String sni, String security, boolean isCommunityTop, double communityScore) {
        this(rawUri, host, port, flag, country, remark, pingMs, sni, security);
        this.isCommunityTop = isCommunityTop;
        this.communityScore = communityScore;
    }

    private void parseQueryParams() {
        if (rawUri == null) return;
        try {
            int qIdx = rawUri.indexOf('?');
            int hashIdx = rawUri.indexOf('#');
            if (qIdx != -1) {
                String query = (hashIdx != -1 && hashIdx > qIdx) ? rawUri.substring(qIdx + 1, hashIdx) : rawUri.substring(qIdx + 1);
                String[] pairs = query.split("&");
                for (String pair : pairs) {
                    int eq = pair.indexOf('=');
                    if (eq != -1) {
                        String key = pair.substring(0, eq).trim();
                        String val = pair.substring(eq + 1).trim();
                        if ("sni".equalsIgnoreCase(key) && (sni == null || sni.isEmpty())) {
                            sni = val;
                        } else if ("security".equalsIgnoreCase(key) && (security == null || security.isEmpty())) {
                            security = val;
                        } else if ("community".equalsIgnoreCase(key) || "community_top".equalsIgnoreCase(key) || "top".equalsIgnoreCase(key)) {
                            isCommunityTop = "1".equals(val) || "true".equalsIgnoreCase(val);
                        } else if ("score".equalsIgnoreCase(key) || "community_score".equalsIgnoreCase(key) || "rating".equalsIgnoreCase(key)) {
                            try {
                                communityScore = Double.parseDouble(val);
                                isCommunityTop = true;
                            } catch (Exception ignored) {}
                        } else if ("badge".equalsIgnoreCase(key) || "community_badge".equalsIgnoreCase(key)) {
                            communityBadge = val;
                        } else if ("type".equalsIgnoreCase(key) && (transport == null || transport.isEmpty())) {
                            transport = val.toLowerCase(java.util.Locale.ROOT);
                        } else if ("flow".equalsIgnoreCase(key) && (flow == null || flow.isEmpty())) {
                            flow = val.toLowerCase(java.util.Locale.ROOT);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    public String getRawUri() { return rawUri; }
    public void setRawUri(String rawUri) { this.rawUri = rawUri; }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public String getFlag() { return flag; }
    public void setFlag(String flag) { this.flag = flag; }

    public String getCountry() { return country; }
    public void setCountry(String country) { this.country = country; }

    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }

    public int getPingMs() { return pingMs; }
    public void setPingMs(int pingMs) {
        this.pingMs = pingMs;
        if (pingMs > 0 && pingMs < 9999) {
            this.pingMeasured = true;
        } else {
            this.pingMeasured = false;
        }
    }

    public boolean isPingMeasured() { return pingMeasured; }
    public void setPingMeasured(boolean measured) { this.pingMeasured = measured; }

    public boolean isAlive() { return isAlive; }
    public void setAlive(boolean alive) { isAlive = alive; }

    public String getSni() {
        if (sni != null && !sni.trim().isEmpty()) {
            return sni.trim();
        }
        parseQueryParams();
        if (sni != null && !sni.trim().isEmpty()) {
            return sni.trim();
        }
        return host;
    }

    public void setSni(String sni) {
        this.sni = sni;
    }

    public String getSecurity() {
        if (security != null && !security.trim().isEmpty()) {
            return security.trim();
        }
        parseQueryParams();
        return security != null ? security.trim() : "none";
    }

    public void setSecurity(String security) {
        this.security = security;
    }

    public boolean isReality() {
        String sec = getSecurity();
        if ("reality".equalsIgnoreCase(sec)) return true;
        return rawUri != null && rawUri.contains("security=reality");
    }

    public boolean isCommunityTop() {
        if (isCommunityTop) return true;
        if (communityScore > 0) return true;
        if (remark != null) {
            String r = remark.toLowerCase(java.util.Locale.ROOT);
            if (r.contains("⭐") || r.contains("сообществ") || r.contains("community") || r.contains("топ сообщества")) {
                return true;
            }
        }
        return false;
    }

    public void setCommunityTop(boolean communityTop) {
        this.isCommunityTop = communityTop;
    }

    public double getCommunityScore() {
        return communityScore;
    }

    public void setCommunityScore(double communityScore) {
        this.communityScore = communityScore;
        if (communityScore > 0) {
            this.isCommunityTop = true;
        }
    }

    public String getCommunityBadge() {
        if (communityBadge != null && !communityBadge.trim().isEmpty()) {
            return communityBadge.trim();
        }
        if (communityScore > 0) {
            return String.format(java.util.Locale.US, "⭐ Топ сообщества (%.1f)", communityScore);
        }
        return "⭐ Топ сообщества";
    }

    public void setCommunityBadge(String communityBadge) {
        this.communityBadge = communityBadge;
    }

    public int getMobileTier() {
        return mobileTier;
    }

    public void setMobileTier(int mobileTier) {
        this.mobileTier = mobileTier;
    }

    public boolean isProvenOnWifi() {
        return provenOnWifi;
    }

    public void setProvenOnWifi(boolean provenOnWifi) {
        this.provenOnWifi = provenOnWifi;
    }

    public boolean isProvenOnCellular() {
        return provenOnCellular;
    }

    public void setProvenOnCellular(boolean provenOnCellular) {
        this.provenOnCellular = provenOnCellular;
    }

    public long getProvenLastSuccessMs() {
        return provenLastSuccessMs;
    }

    public void setProvenLastSuccessMs(long provenLastSuccessMs) {
        this.provenLastSuccessMs = provenLastSuccessMs;
    }

    public boolean isProvenAny() {
        return provenOnWifi || provenOnCellular;
    }

    public String getDisplayName() {
        return flag + " " + country;
    }

    public String getCity() {
        if (country != null) {
            String c = country.toLowerCase(java.util.Locale.ROOT);
            if (c.contains("герман") || c.contains("germany") || c.contains("de")) return "Франкфурт";
            if (c.contains("финлянд") || c.contains("finland") || c.contains("fi")) return "Хельсинки";
            if (c.contains("нидерланд") || c.contains("netherlands") || c.contains("nl")) return "Амстердам";
            if (c.contains("сша") || c.contains("usa") || c.contains("us")) return "Нью-Йорк";
            if (c.contains("польш") || c.contains("poland") || c.contains("pl")) return "Варшава";
            if (c.contains("сингапур") || c.contains("singapore") || c.contains("sg")) return "Сингапур";
            if (c.contains("швеци") || c.contains("sweden") || c.contains("se")) return "Стокгольм";
            if (c.contains("великобрит") || c.contains("uk") || c.contains("gb")) return "Лондон";
            if (c.contains("болгар") || c.contains("bulgaria") || c.contains("bg")) return "София";
            if (c.contains("франци") || c.contains("france") || c.contains("fr")) return "Париж";
            if (c.contains("япони") || c.contains("japan") || c.contains("jp")) return "Токио";
        }
        return country != null ? country : "Европа";
    }

    public boolean isForeign() {
        if (flag != null && flag.contains("🇷🇺")) return false;
        if (country != null) {
            String c = country.toLowerCase(java.util.Locale.ROOT);
            if (c.contains("росси") || c.contains("russia") || c.contains("рф") || c.contains("moscow") || c.contains("spb")) {
                return false;
            }
        }
        if (remark != null) {
            String r = remark.toLowerCase(java.util.Locale.ROOT);
            if (r.contains("росси") || r.contains("russia") || r.contains("рф")) {
                return false;
            }
        }
        return true;
    }

    public boolean isVip() {
        return remark != null && (remark.contains("VIP") || remark.contains("Turbo") || remark.contains("⚡"));
    }

    public String getFormattedPing() {
        if (pingMs <= 0 || pingMs >= 9999) return "n/a";
        return pingMs + " ms";
    }

    public String getServerKey() {
        return (host != null ? host.trim().toLowerCase() : "") + ":" + port;
    }

    public String getConfigIdentityKey() {
        String h = host != null ? host.trim() : "";
        String proto = getProtocol();
        String trans = getTransportType();
        String sec = getSecurity();
        String serverSni = getSni();
        return (h + ":" + port + ":"
                + (proto != null ? proto.trim() : "") + ":"
                + (trans != null ? trans.trim() : "") + ":"
                + (sec != null ? sec.trim() : "") + ":"
                + (serverSni != null ? serverSni.trim() : ""))
                .toLowerCase(java.util.Locale.ROOT);
    }

    public String getProtocol() {
        if (rawUri == null) return "vless";
        int idx = rawUri.indexOf("://");
        if (idx <= 0) return "vless";
        return rawUri.substring(0, idx).trim().toLowerCase(java.util.Locale.ROOT);
    }

    public String getTransportType() {
        if (transport == null || transport.isEmpty()) {
            parseQueryParams();
        }
        if (transport == null || transport.isEmpty() || "raw".equalsIgnoreCase(transport)) {
            return "tcp";
        }
        return transport.toLowerCase(java.util.Locale.ROOT);
    }

    public String getFlow() {
        if (flow == null) {
            parseQueryParams();
        }
        return flow != null ? flow.trim().toLowerCase(java.util.Locale.ROOT) : "";
    }

    public static boolean isIpv4Literal(String value) {
        if (value == null) return false;
        String v = value.trim();
        String[] parts = v.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            try {
                int oct = Integer.parseInt(p);
                if (oct < 0 || oct > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    public boolean isIpv4Host() {
        return isIpv4Literal(host);
    }

    public String getSubnet24() {
        if (host == null) return "";
        String h = host.trim().toLowerCase(java.util.Locale.ROOT);
        if (isIpv4Literal(h)) {
            int lastDot = h.lastIndexOf('.');
            if (lastDot > 0) return h.substring(0, lastDot);
        }
        return h;
    }

    public static boolean isCloudflareCdnHost(String h) {
        if (h == null) return false;
        String ip = h.trim().toLowerCase(java.util.Locale.ROOT);
        return ip.startsWith("104.16.") || ip.startsWith("104.17.") || ip.startsWith("104.18.")
                || ip.startsWith("104.19.") || ip.startsWith("104.20.") || ip.startsWith("104.21.")
                || ip.startsWith("104.22.") || ip.startsWith("104.24.") || ip.startsWith("104.25.")
                || ip.startsWith("104.26.") || ip.startsWith("104.27.")
                || ip.startsWith("172.64.") || ip.startsWith("172.65.") || ip.startsWith("172.66.")
                || ip.startsWith("172.67.") || ip.startsWith("162.158.") || ip.startsWith("162.159.")
                || ip.startsWith("188.114.") || ip.startsWith("198.41.") || ip.startsWith("141.101.")
                || ip.startsWith("108.162.") || ip.startsWith("173.245.") || ip.startsWith("190.93.")
                || ip.endsWith("cloudflare.com") || ip.endsWith(".workers.dev");
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        VpnServer vpnServer = (VpnServer) o;
        if (port != vpnServer.port) return false;
        return host != null ? host.equalsIgnoreCase(vpnServer.host) : vpnServer.host == null;
    }

    @Override
    public int hashCode() {
        int result = host != null ? host.toLowerCase().hashCode() : 0;
        result = 31 * result + port;
        return result;
    }

    @Override
    public String toString() {
        return flag + " " + country + " (" + host + ":" + port + ")";
    }
}
