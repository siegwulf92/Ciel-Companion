package com.cielcompanion.util;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpRequest;
import java.security.SecureRandom;
import java.util.HexFormat;

public final class LocalRouter {
    private static final String TOKEN = RuntimeProfile.isPublicBuild() ? newToken() : "";

    private LocalRouter() {}

    private static String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public static void configureChild(ProcessBuilder process) {
        if (!TOKEN.isEmpty()) {
            process.environment().put("CIEL_LOCAL_ROUTER_TOKEN", TOKEN);
        }
    }

    static boolean isRouterEndpoint(URI uri) {
        String host = uri.getHost();
        return "http".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                && uri.getPort() == 8000
                && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host));
    }

    public static HttpRequest.Builder request(URI uri) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri);
        if (!TOKEN.isEmpty() && isRouterEndpoint(uri)) {
            request.header("Authorization", "Bearer " + TOKEN);
        }
        return request;
    }

    public static HttpURLConnection open(URL url) throws IOException {
        if (TOKEN.isEmpty() || !isRouterEndpoint(URI.create(url.toExternalForm()))) {
            return (HttpURLConnection) url.openConnection();
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Authorization", "Bearer " + TOKEN);
        return connection;
    }

    public static String readinessPath() {
        return RuntimeProfile.isPublicBuild() ? "/healthz" : "/docs";
    }
}
