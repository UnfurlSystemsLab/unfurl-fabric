package com.unfurl.fabric.studio;

import com.unfurl.fabric.assembly.*;
import com.unfurl.dcp.trust.VerificationKeySet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Adapter: resolves only host-approved tenant release locators, then delegates verification to the release service. */
public final class StudioPublishedAssemblies {
    /** Host-only locator; repository never appears in a browser response. */
    record Locator(String tenantId, String id, String repository, String uri, String version) { }
    /** DTO: verified release metadata used by Studio's picker. */
    public record Release(String id, String uri, String version, String family, String profile) { }
    /** Command DTO: identifies an approved release and names the new draft. */
    public record ForkRequest(String releaseId, String displayName) { }

    /** Read strict host configuration; a tenant cannot supply or discover another tenant's repository path. */
    private List<Locator> locators(String tenant) throws IOException {
        String config = System.getProperty("unfurl.studio.publishedAssemblies",
                System.getenv().getOrDefault("UNFURL_STUDIO_PUBLISHED_ASSEMBLIES", "[]"));
        Locator[] configured = StudioJson.mapper().readValue(config, Locator[].class);
        List<Locator> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Locator locator : configured) {
            if (!Objects.equals(tenant, locator.tenantId())) continue;
            if (locator.id() == null || locator.id().isBlank() || !ids.add(locator.id())
                    || locator.repository() == null || locator.uri() == null || locator.version() == null) {
                throw new IOException("invalid or duplicate published assembly configuration");
            }
            result.add(locator);
        }
        return List.copyOf(result);
    }

    /** Verify an approved release afresh at each use; never trust a picker answer as admission. */
    AssemblyStorageService.VerifiedRelease read(String tenant, String id, VerificationKeySet keys) throws IOException {
        Locator locator = locators(tenant).stream().filter(item -> Objects.equals(item.id(), id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("RELEASE_UNKNOWN: release is not approved for this tenant"));
        return new AssemblyStorageService(new FileArtifactRepository(Path.of(locator.repository())), keys)
                .readVerifiedRelease(locator.uri(), locator.version());
    }

    /** List verified metadata only, failing explicitly on any invalid configured release. */
    List<Release> list(String tenant, VerificationKeySet keys) throws IOException {
        List<Release> result = new ArrayList<>();
        for (Locator locator : locators(tenant)) {
            var index = read(tenant, locator.id(), keys).index();
            result.add(new Release(locator.id(), index.uri(), index.releaseVersion(), index.family(), index.profile()));
        }
        return List.copyOf(result);
    }
}
