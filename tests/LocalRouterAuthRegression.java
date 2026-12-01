import com.cielcompanion.util.LocalRouter;

import java.net.URI;

public final class LocalRouterAuthRegression {
    public static void main(String[] args) {
        ProcessBuilder child = new ProcessBuilder();
        LocalRouter.configureChild(child);
        String token = child.environment().get("CIEL_LOCAL_ROUTER_TOKEN");
        if (token == null || !token.matches("[a-f0-9]{64}")) {
            throw new AssertionError("Public router must receive a randomly generated credential");
        }
        var local = LocalRouter.request(URI.create("http://127.0.0.1:8000/healthz")).build();
        if (!local.headers().firstValue("Authorization").orElse("").equals("Bearer " + token)) {
            throw new AssertionError("Local requests must use the same credential as the child");
        }
        for (String url : new String[] {"https://localhost:8000/", "http://localhost:8080/",
                "http://localhost.example.test:8000/", "http://127.0.0.1@elsewhere.test:8000/"}) {
            if (LocalRouter.request(URI.create(url)).build().headers().firstValue("Authorization").isPresent()) {
                throw new AssertionError("Public router credential escaped the loopback route");
            }
        }
        System.out.println("Public router credential transport regression passed.");
    }
}
