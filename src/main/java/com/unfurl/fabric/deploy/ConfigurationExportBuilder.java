package com.unfurl.fabric.deploy;

import com.unfurl.dcp.authoredconfig.AuthoredConfigurationException;
import com.unfurl.dcp.authoredconfig.ConfigurationManifest;
import com.unfurl.dcp.authoredconfig.ConfigurationManifestCodec;
import com.unfurl.dcp.authoredconfig.ExportEnvelope;
import com.unfurl.dcp.trust.SigningKeyRef;
import com.unfurl.deployment.spi.ConfigurationExportReader;
import com.unfurl.fabric.signing.FabricContractSigner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builder (Fabric HLD-authored-configuration-export sections 5 and 7.3; LLD-fabric-studio-api, <em>Authored configuration
 * export</em>): turns the answers of one deployment's components into a configuration export. Each {@code 200} is checked
 * as an export envelope against its declaring claim and the tenant (DCP {@link ExportEnvelope}); every other answer is its
 * section 7.3 code. With every declaring component valid, it writes the manifest in DCP's canonical JSON, signs it with the
 * signer that signs the deployment's contracts, and writes the deterministic ZIP of section 5.3. Any failure refuses the
 * whole export, naming every failing component: nothing partial is built.
 */
public final class ConfigurationExportBuilder {
    /** Every declaring component answered a valid envelope; the export is built. */
    public static final String EXPORTED = "CONFIGURATION_EXPORTED";
    /** The worker maps no origin for a component's service. */
    public static final String SERVICE_UNMAPPED = "CONFIGURATION_EXPORT_SERVICE_UNMAPPED";
    /** A component did not answer, timed out or answered other than {@code 200}. */
    public static final String UNREACHABLE = "CONFIGURATION_EXPORT_UNREACHABLE";
    /** {@code 401} or {@code 403}. */
    public static final String UNAUTHORIZED = "CONFIGURATION_EXPORT_UNAUTHORIZED";
    /** An envelope broke a rule of section 5.1. */
    public static final String INVALID = AuthoredConfigurationException.Code.CONFIGURATION_EXPORT_INVALID.name();
    /** A response over 16 MiB or 5000 files, or an export over a runtime input's bounds. */
    public static final String TOO_LARGE = AuthoredConfigurationException.Code.CONFIGURATION_EXPORT_TOO_LARGE.name();
    /** The export's manifest entry name. */
    public static final String MANIFEST = "manifest.json";
    /** A runtime input's bounds, which the stored export obeys (D-SEQ): archive bytes, entries and expanded bytes. */
    static final int MAX_ARCHIVE = 16 * 1024 * 1024;
    static final int MAX_ENTRIES = 5000;
    static final long MAX_EXPANDED = 64L * 1024 * 1024;
    // 00:00:02, not 00:00:00: that DOS value marks "before 1980" and makes the writer add an extended-timestamp field.
    private static final LocalDateTime DOS_EPOCH = LocalDateTime.of(1980, 1, 1, 0, 0, 2);

    /**
     * Value Object: a component whose claim declares authored configuration (DCP HLD-C2 A.16).
     *
     * @param claimUri     its claim URI
     * @param claimVersion its claim version
     * @param format       the format its claim declares
     */
    public record Declared(String claimUri, String claimVersion, String format) {
        /** Requires every field. */
        public Declared {
            Objects.requireNonNull(claimUri, "claimUri");
            Objects.requireNonNull(claimVersion, "claimVersion");
            Objects.requireNonNull(format, "format");
        }
    }

    /** A component's place in the result. */
    public enum State {
        /** Its configuration is in the export. */
        INCLUDED,
        /** Its claim does not declare authored configuration; it is listed as not exportable. */
        NOT_DECLARED,
        /** Its answer refused the export. */
        FAILED
    }

    /**
     * Value Object: one component's outcome, as the operation's result reports it; never a file's content.
     *
     * @param claimUri     the claim URI
     * @param claimVersion the claim version
     * @param state        its place in the result
     * @param files        how many files it exported (0 unless {@code INCLUDED})
     * @param bundleDigest its component bundle digest when {@code INCLUDED}, else {@code null}
     * @param code         the section 7.3 code when {@code FAILED}, else {@code null}
     * @param detail       the broken rule when {@code FAILED}, naming paths, never content; else {@code null}
     */
    public record ComponentOutcome(String claimUri, String claimVersion, State state, int files, String bundleDigest, String code,
                                   String detail) {
    }

    /**
     * Value Object: a built export.
     *
     * @param archive        the deterministic ZIP
     * @param manifest       its manifest
     * @param manifestSha256 the SHA-256 of {@code manifest.json}'s bytes
     * @param components     every component's outcome, in manifest order: the included, then the not declared
     */
    public record Built(byte[] archive, ConfigurationManifest manifest, String manifestSha256, List<ComponentOutcome> components) {
        /** Defensive copies. */
        public Built {
            archive = archive.clone();
            components = List.copyOf(components);
        }

        /** The archive, copied. */
        @Override
        public byte[] archive() {
            return archive.clone();
        }
    }

    /** The export was refused: {@link #code()} is the first failing component's, and {@link #components()} names each. */
    public static final class Refused extends RuntimeException {
        private final String code;
        private final transient List<ComponentOutcome> components;

        Refused(String code, String message, List<ComponentOutcome> components) {
            super(code + ": " + message);
            this.code = code;
            this.components = List.copyOf(components);
        }

        /** The section 7.3 code. */
        public String code() {
            return code;
        }

        /** Every component's outcome. */
        public List<ComponentOutcome> components() {
            return components;
        }
    }

    /**
     * Builds the export.
     *
     * @param tenant       the tenant the components were read for, and the manifest's
     * @param rootContract the canonical bytes of the source deployment's signed root contract
     * @param source       where the export was read
     * @param declared     the components whose claims declare A.16, in request order
     * @param notDeclared  the deployment's other components, as {@code claimUri@claimVersion} pairs
     * @param answers      one answer per declared component, in the same order
     * @param signer       the signer that signs the deployment's contracts
     * @return the built export
     * @throws Refused naming every failing component; nothing is built
     */
    public Built build(String tenant, byte[] rootContract, ConfigurationManifest.Source source, List<Declared> declared,
                       List<ConfigurationManifest.NotExportable> notDeclared, List<ConfigurationExportReader.Answer> answers,
                       FabricContractSigner signer) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(rootContract, "rootContract");
        Objects.requireNonNull(signer, "signer");
        if (declared.size() != answers.size()) throw new IllegalArgumentException("one answer per declared component is required");
        List<Integer> order = new ArrayList<>();
        for (int index = 0; index < declared.size(); index++) order.add(index);
        order.sort(Comparator.comparing((Integer index) -> declared.get(index).claimUri()).thenComparing(index -> declared.get(index).claimVersion()));
        List<ComponentOutcome> outcomes = new ArrayList<>();
        List<ExportEnvelope> envelopes = new ArrayList<>();
        String firstCode = null;
        String firstDetail = null;
        for (int index : order) {
            Declared component = declared.get(index);
            ConfigurationExportReader.Answer answer = answers.get(index);
            if (!answer.claimUri().equals(component.claimUri()) || !answer.claimVersion().equals(component.claimVersion())) {
                throw new IllegalArgumentException("answers are not in request order");
            }
            String code;
            String detail;
            ExportEnvelope envelope = null;
            switch (answer.status()) {
                case OK -> {
                    try {
                        envelope = ExportEnvelope.parse(answer.body(), component.format(), tenant);
                        code = null;
                        detail = null;
                    } catch (AuthoredConfigurationException broken) {
                        code = broken.code().name();
                        detail = broken.detail();
                    }
                }
                case UNMAPPED -> { code = SERVICE_UNMAPPED; detail = "the worker maps no origin for the component's service; map it in the worker setting unfurl.worker.functional.endpoints"; }
                case UNAUTHORIZED -> { code = UNAUTHORIZED; detail = "the export route answered HTTP " + answer.httpStatus(); }
                case HTTP_STATUS -> { code = UNREACHABLE; detail = "the export route answered HTTP " + answer.httpStatus(); }
                case UNREACHABLE -> { code = UNREACHABLE; detail = "the export route could not be reached"; }
                case TIMEOUT -> { code = UNREACHABLE; detail = "the export route did not answer in time"; }
                case TOO_LARGE -> { code = TOO_LARGE; detail = "the answer is over 16 MiB, or the export's answers over 64 MiB"; }
                default -> throw new IllegalStateException("unknown answer status " + answer.status());
            }
            if (code == null) {
                envelopes.add(envelope);
                outcomes.add(new ComponentOutcome(component.claimUri(), component.claimVersion(), State.INCLUDED, envelope.files().size(), null, null, null));
            } else {
                envelopes.add(null);
                outcomes.add(new ComponentOutcome(component.claimUri(), component.claimVersion(), State.FAILED, 0, null, code, detail));
                if (firstCode == null) {
                    firstCode = code;
                    firstDetail = component.claimUri() + "@" + component.claimVersion() + ": " + detail;
                }
            }
        }
        List<ConfigurationManifest.NotExportable> notExportable = new ArrayList<>(notDeclared);
        notExportable.sort(Comparator.comparing(ConfigurationManifest.NotExportable::claimUri).thenComparing(ConfigurationManifest.NotExportable::claimVersion));
        for (ConfigurationManifest.NotExportable entry : notExportable) {
            outcomes.add(new ComponentOutcome(entry.claimUri(), entry.claimVersion(), State.NOT_DECLARED, 0, null, null, null));
        }
        if (firstCode != null) {
            long failing = outcomes.stream().filter(outcome -> outcome.state() == State.FAILED).count();
            throw new Refused(firstCode, firstDetail + (failing > 1 ? " (and " + (failing - 1) + " more)" : ""), outcomes);
        }
        return assemble(tenant, rootContract, source, order.stream().map(declared::get).toList(), envelopes, notExportable, outcomes, signer);
    }

    /** Writes the manifest, signs it, and writes the archive; the included outcomes gain their bundle digests. */
    private static Built assemble(String tenant, byte[] rootContract, ConfigurationManifest.Source source, List<Declared> ordered,
                                  List<ExportEnvelope> envelopes, List<ConfigurationManifest.NotExportable> notExportable,
                                  List<ComponentOutcome> outcomes, FabricContractSigner signer) {
        List<ConfigurationManifest.Component> components = new ArrayList<>();
        TreeMap<String, byte[]> entries = new TreeMap<>();
        long expanded = 0;
        for (int index = 0; index < ordered.size(); index++) {
            String folder = "c" + (index + 1);
            List<ConfigurationManifest.File> files = new ArrayList<>();
            for (ExportEnvelope.File file : envelopes.get(index).files()) {
                byte[] bytes = file.bytes();
                files.add(new ConfigurationManifest.File(file.path(), file.sha256(), bytes.length));
                entries.put("components/" + folder + "/" + file.path(), bytes);
                expanded += bytes.length;
            }
            Declared component = ordered.get(index);
            components.add(new ConfigurationManifest.Component(folder, component.claimUri(), component.claimVersion(), component.format(), files));
        }
        ConfigurationManifest manifest = new ConfigurationManifest(ConfigurationManifest.VERSION,
                ConfigurationManifestCodec.rootContractHash(rootContract), tenant, source, components, notExportable);
        byte[] manifestBytes = ConfigurationManifestCodec.write(ConfigurationManifestCodec.sign(manifest, signer,
                new SigningKeyRef(signer.keyFingerprint())));
        entries.put(MANIFEST, manifestBytes);
        expanded += manifestBytes.length;
        if (entries.size() > MAX_ENTRIES || expanded > MAX_EXPANDED) {
            throw new Refused(TOO_LARGE, "the export holds " + entries.size() + " files and " + expanded
                    + " bytes; a runtime input holds at most " + MAX_ENTRIES + " files and " + MAX_EXPANDED + " bytes", outcomes);
        }
        byte[] archive = archive(entries);
        if (archive.length > MAX_ARCHIVE) {
            throw new Refused(TOO_LARGE, "the export archive is " + archive.length + " bytes; a runtime input is at most " + MAX_ARCHIVE, outcomes);
        }
        List<ComponentOutcome> digested = new ArrayList<>();
        int included = 0;
        for (ComponentOutcome outcome : outcomes) {
            digested.add(outcome.state() != State.INCLUDED ? outcome : new ComponentOutcome(outcome.claimUri(), outcome.claimVersion(),
                    State.INCLUDED, outcome.files(), ConfigurationManifestCodec.bundleDigest(components.get(included++)), null, null));
        }
        return new Built(archive, manifest, DeploymentWorkspace.hash(manifestBytes), digested);
    }

    /**
     * The deterministic ZIP of section 5.3: entries in code-unit order of their names, every timestamp 1980-01-01T00:00:02,
     * no extra fields, no comments, DEFLATE at level 9, no directory entries.
     */
    public static byte[] archive(java.util.SortedMap<String, byte[]> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out, java.nio.charset.StandardCharsets.UTF_8)) {
            zip.setMethod(ZipOutputStream.DEFLATED);
            zip.setLevel(Deflater.BEST_COMPRESSION);
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                ZipEntry zipEntry = new ZipEntry(entry.getKey());
                zipEntry.setTimeLocal(DOS_EPOCH);
                zip.putNextEntry(zipEntry);
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        } catch (IOException impossible) {
            throw new IllegalStateException("an in-memory archive cannot fail", impossible);
        }
        return out.toByteArray();
    }
}
