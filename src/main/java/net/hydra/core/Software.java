package net.hydra.core;

import java.util.List;

/**
 * One downloadable server core: what to fetch, how to prove it arrived intact, and what it needs to
 * run.
 *
 * <p>The checksum is not optional decoration. These files come from the internet and end up as the
 * process we supervise, so a download without a published checksum is a download we cannot trust - 
 * and the catalogue says so rather than pretending.
 */
public record Software(String provider, String providerName, String version, String buildId, String fileName,
                       String url, String checksum, Checksum checksumAlgorithm, long size, int minimumJava,
                       List<String> recommendedFlags, boolean installerRequired) {

    public enum Checksum {
        SHA256("sha256"),
        SHA1("sha1"),
        MD5("md5"),
        /** The provider publishes no checksum; we download over TLS and record what we got. */
        NONE("none");

        private final String label;

        Checksum(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public Software {
        recommendedFlags = recommendedFlags == null ? List.of() : List.copyOf(recommendedFlags);
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("software needs a provider");
        }
        if (fileName == null || fileName.isBlank() || fileName.contains("/") || fileName.contains("\\")) {
            throw new IllegalArgumentException("software needs a plain file name, was <" + fileName + ">");
        }
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("software needs a download url");
        }
    }

    /** True when the provider published something we can verify the download against. */
    public boolean isVerifiable() {
        return checksumAlgorithm != Checksum.NONE && checksum != null && !checksum.isBlank();
    }

    public String describe() {
        return providerName + " " + version + (buildId == null || buildId.isBlank() ? "" : " build " + buildId);
    }
}
