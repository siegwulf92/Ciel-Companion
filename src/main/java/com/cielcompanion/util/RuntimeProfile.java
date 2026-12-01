package com.cielcompanion.util;

import java.nio.file.Files;

public final class RuntimeProfile {
    private static final boolean PUBLIC_BUILD = resolvePublicBuild();

    private RuntimeProfile() {}

    public static boolean isPublicBuild() {
        return PUBLIC_BUILD;
    }

    private static boolean resolvePublicBuild() {
        String profile = System.getenv("CIEL_RUNTIME_PROFILE");
        return (profile != null && "public".equalsIgnoreCase(profile.strip()))
                || Files.exists(ProjectPaths.root().resolve(".local/public-runtime"));
    }
}
