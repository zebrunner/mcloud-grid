package com.zebrunner.mcloud.grid.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hides the secrets of capabilities the hub shows to anyone who reaches it: the personal STF token
 * (zebrunner:STF_TOKEN), the remote ADB address of the device (remoteURL), passwords, keys and the credentials of URLs.
 */
public final class SecretMasking {
    public static final String MASK = "*****";

    // the names of secrets, without the vendor prefix: a bare 'key' is not one (e.g. 'unicodeKeyboard')
    private static final Pattern SECRET_NAME = Pattern.compile(
            "token|passw|secret|credential|signature|apikey|api_key|accesskey|access_key|privatekey|private_key|authorization|cookie");
    private static final String[] SECRET_NAMES = {"remoteurl", "sig"};
    // user:password@ of a URL
    private static final Pattern URL_USER_INFO = Pattern.compile("(?i)\\b([a-z][a-z0-9+.-]*://)[^/?#@\\s]+@");
    // a query parameter with the name of a secret, e.g. ?token=... or &X-Amz-Signature=...
    private static final Pattern URL_SECRET_PARAMETER = Pattern.compile("([?&][^=&#\\s]+=)([^&#\\s]*)");
    // the registration token of a node and the STF token of a session in a log message: JSON (the registration request
    // Selenium logs with -debug), a map or the capabilities of a session request (Capabilities {zebrunner:STF_TOKEN: ...})
    private static final Pattern LOG_SECRET = Pattern.compile("((?:" + NodeRegistrationToken.CUSTOM_KEY + "|STF_TOKEN)\"?\\s*[:=]\\s*\"?)[^\",}\\s]+");
    // the value of a secret header in the debug logs of the HTTP clients (org.apache.http.headers, org.apache.http.wire) and
    // of Jetty: the STF token of the hub or of a user, the node token of a node, the secret of stf-proxy (HubAuth)
    private static final Pattern SECRET_HEADER = Pattern.compile(
            "(?i)((?:authorization|" + NodeRegistrationToken.HEADER + "|" + NodeHubToken.HEADER + "|x-mcloud-token|x-mcloud-auth):\\s*(?:(?:bearer|basic)\\s+)?)[^\\s\"\\[\\],]+");
    // a node token anywhere in a log message keeps its label only
    private static final Pattern NODE_TOKEN = Pattern.compile("(\\bmcn1\\.[a-z0-9-]{1,40}\\.)[A-Za-z0-9_-]+");
    // a hub token anywhere in a log message keeps its prefix only
    private static final Pattern HUB_TOKEN = Pattern.compile("(\\b" + Pattern.quote(NodeHubToken.PREFIX) + ")[A-Za-z0-9_-]+");

    private SecretMasking() {
        //hide
    }

    public static boolean isSecretName(String name) {
        if (name == null) {
            return false;
        }
        String bare = name.substring(name.indexOf(':') + 1).toLowerCase(Locale.ROOT);
        for (String secret : SECRET_NAMES) {
            if (bare.equals(secret)) {
                return true;
            }
        }
        return SECRET_NAME.matcher(bare).find();
    }

    /**
     * @return a copy of the capabilities with the values of secret names and the credentials of URLs masked, nested maps and lists too
     */
    public static Map<String, Object> mask(Map<String, ?> capabilities) {
        Map<String, Object> masked = new LinkedHashMap<>();
        capabilities.forEach((name, value) -> masked.put(name, value != null && isSecretName(name) ? MASK : maskValue(value)));
        return masked;
    }

    @SuppressWarnings("unchecked")
    private static Object maskValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> map = new LinkedHashMap<>();
            ((Map<Object, Object>) value).forEach((name, nested) -> map.put(String.valueOf(name), nested));
            return mask(map);
        }
        if (value instanceof List) {
            List<Object> list = new ArrayList<>();
            for (Object nested : (List<Object>) value) {
                list.add(maskValue(nested));
            }
            return list;
        }
        if (value instanceof String) {
            return maskUrl((String) value);
        }
        return value;
    }

    /**
     * @return the log message with the registration tokens, the node tokens, the STF tokens and the values of the
     * Authorization, X-MCloud-Node-Token, X-MCloud-Hub-Token, X-MCloud-Token and X-MCloud-Auth headers masked
     */
    public static String maskLogMessage(String message) {
        if (message == null) {
            return null;
        }
        String masked = message;
        if (masked.contains(NodeRegistrationToken.CUSTOM_KEY) || masked.contains("STF_TOKEN")) {
            masked = LOG_SECRET.matcher(masked).replaceAll("$1" + MASK);
        }
        String lower = masked.toLowerCase(Locale.ROOT);
        if (lower.contains("authorization") || lower.contains(NodeRegistrationToken.HEADER.toLowerCase(Locale.ROOT))
                || lower.contains(NodeHubToken.HEADER.toLowerCase(Locale.ROOT)) || lower.contains("x-mcloud-token") || lower.contains("x-mcloud-auth")) {
            masked = SECRET_HEADER.matcher(masked).replaceAll("$1" + MASK);
        }
        if (masked.contains(NodeToken.PREFIX)) {
            masked = NODE_TOKEN.matcher(masked).replaceAll("$1" + MASK);
        }
        if (masked.contains(NodeHubToken.PREFIX)) {
            masked = HUB_TOKEN.matcher(masked).replaceAll("$1" + MASK);
        }
        return masked;
    }

    /**
     * @return the text with the user info of its URLs and their query parameters of secret names masked
     */
    public static String maskUrl(String text) {
        if (text.indexOf("://") < 0) {
            return text;
        }
        String masked = URL_USER_INFO.matcher(text).replaceAll("$1" + MASK + "@");
        Matcher parameter = URL_SECRET_PARAMETER.matcher(masked);
        StringBuilder result = new StringBuilder();
        while (parameter.find()) {
            String name = parameter.group(1).substring(1, parameter.group(1).length() - 1);
            String replacement = isSecretName(name) ? parameter.group(1) + MASK : parameter.group();
            parameter.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        parameter.appendTail(result);
        return result.toString();
    }
}
