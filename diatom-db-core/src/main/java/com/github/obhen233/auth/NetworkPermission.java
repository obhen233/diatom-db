package com.github.obhen233.auth;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * 主机白名单匹配（P28）：{@code 'user'@'host'} 账号的连接主机判定。
 * <p>
 * 规则形态（对齐 MySQL host 语法子集）：
 * <ul>
 *   <li>{@code %}（或 null/空）→ 任意主机；</li>
 *   <li>尾随 {@code %}（如 {@code 192.168.%}）→ 前缀匹配（主机名/地址文本前缀）；</li>
 *   <li>{@code a.b.c.d/n}（CIDR）→ 按 IP 网络段匹配；</li>
 *   <li>其余 → 精确匹配（大小写不敏感）。</li>
 * </ul>
 * 规则非法（非 IP CIDR、无斜杠等）时退化为精确/前缀文本匹配，不抛异常。
 */
public final class NetworkPermission {

    private NetworkPermission() {
    }

    /** 对端主机是否落在规则允许范围内。 */
    public static boolean matches(String peerHost, String pattern) {
        if (pattern == null || pattern.isEmpty() || "%".equals(pattern)) {
            return true; // 任意主机
        }
        if (peerHost == null || peerHost.isEmpty()) {
            return false;
        }
        String p = pattern.trim();
        String h = peerHost.trim();
        if (p.endsWith("%")) {
            return h.regionMatches(true, 0, p, 0, p.length() - 1);
        }
        int slash = p.indexOf('/');
        if (slash > 0) {
            return matchesCidr(h, p.substring(0, slash), prefixBits(p.substring(slash + 1)));
        }
        return h.equalsIgnoreCase(p);
    }

    /** CIDR 匹配：对端 IP 的前 prefix 位与网络地址一致；任一解析失败 → false。 */
    private static boolean matchesCidr(String host, String network, int prefix) {
        if (prefix < 0) {
            return false;
        }
        try {
            byte[] hb = InetAddress.getByName(host).getAddress();
            byte[] nb = InetAddress.getByName(network).getAddress();
            if (hb.length != nb.length) {
                return false;
            }
            int fullBytes = prefix / 8;
            int remBits = prefix % 8;
            if (fullBytes > hb.length) {
                return false;
            }
            for (int i = 0; i < fullBytes; i++) {
                if (hb[i] != nb[i]) {
                    return false;
                }
            }
            if (remBits > 0 && fullBytes < hb.length) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                if ((hb[fullBytes] & mask) != (nb[fullBytes] & mask)) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** 解析 CIDR 前缀长度；非法返回 -1。 */
    private static int prefixBits(String s) {
        try {
            int n = Integer.parseInt(s.trim());
            return (n < 0 || n > 128) ? -1 : n;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
