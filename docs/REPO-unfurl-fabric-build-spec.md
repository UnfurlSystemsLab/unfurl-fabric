# REPO: unfurl-fabric Build Spec

This document captures the local build and verification contract for `unfurl-fabric`.

## Module

Studio target-bound execution consumes deployment-spi transitively through emitter-spi. It adds
`StudioDeploymentOperations` (private journal/executor), retained `StudioEmitPlanRunner` realization
and tenant API routes described in the Studio LLD. Keep SDK/process integration behind installed
target adapters. Validate durable idempotency, environment locks, stale snapshot refusal and UI
transport; do not count apply results as live health or performance validation.

The execution-host adapter uses neutral `DeploymentWorker`. Test actual authenticated HTTP with
controlled target effects, destination idempotency and uncertainty, scope/path/digest refusal,
and immutable Compose named-volume delivery. `Dockerfile.worker` adds CLI tools only to a dedicated
worker image. Studio never mounts a Docker socket; execution profiles remain platform configuration.

Studio deployment-secret setup implements the substrate `SecretResolver` port. The filesystem adapter stores AES-GCM
ciphertext and an owner-only master key under `studio-deployment-secrets/` beside state. No secret is stored in state,
snapshots, diagnostics or exports. The CLI resolves explicit `--studio-tenant` and `--studio-environment` inputs through
this port only at local Compose apply; optional `--studio-state-path` selects the shared state/secret storage location.

```text
unfurl-fabric
groupId: com.unfurl.fabric
artifactId: unfurl-fabric
java: 21+
packaging: jar
```

The root `pom.xml` is a reactor aggregator. `unfurl-fabric` is a standalone Maven module and not a child of the root POM.

## Common Commands

Run the Fabric module tests:

```bash
mvn -pl unfurl-fabric -am test
```

Run only tests from inside the module:

```bash
cd unfurl-fabric
mvn test
```

Package the Studio server jar:

```bash
mvn -pl unfurl-fabric -am package
```

The normal module jar and the shaded Studio server jar both embed the Fabric DCP catalog manifest at:

```text
META-INF/unfurl-catalog.yaml
```

This manifest is the DCP-backed catalog claim for the Fabric Studio control-plane component. JAR admission and package
scanning must be able to read it without loading any Fabric classes.

The shade plugin writes:

```text
unfurl-fabric/target/unfurl-fabric-studio-server.jar
```

## Studio Server

Run from the packaged jar:

```bash
java -jar unfurl-fabric/target/unfurl-fabric-studio-server.jar --port 7878
```

Useful flags:

```text
--bind <address>
--port <port>
--state-path <path>
--asset-root <path>
--event-bus <in-memory|redis|kafka>
--redis-url <url>
--kafka-bootstrap-servers <host:port>
--kafka-topic <topic>
```

The server prints the listening URL on startup. It warns when bound to a non-loopback address because no built-in production authentication is configured.

## CLI Surface

`com.unfurl.fabric.cli.FabricCli` dispatches these commands:

```text
scan
list-capabilities
plan
compile
dry-run
sign
verify
explain
diff
explain-rejection
explain-substrate
ask-advisor
analyze-workflow
emit
runtime-bindings
deploy
apply
explain-deployment
resolve-deployment
assembly-init
assembly-publish
assembly-verify
assembly-bind
assembly-verify-binding
```

**Hosted in-process components** (`HLD-in-process-component-hosting.md`; no new commands). Implemented in the CLI: scan,
plan/compile placement and pins, `sign --dcp-runtime-bundle` (with `--catalog`), `runtime-bindings --component-config`
(with `--catalog`), `emit`/`deploy --catalog` overlay input and export lines, `verify --catalog` companion drift,
`plan` and `explain-deployment` hosting lines; Studio companion admission and the `hosted-components.json` compile
audit:

- `scan` indexes companion jars by `pom.properties` and reports `companions=N`; identical bytes deduplicate, and
  different bytes under the same coordinates are `CATALOG_COMPANION_CONFLICT`, naming both files.
- `plan`/`compile` resolve host placement and companions; `compile` writes the host as consumer and
  `companionArtifacts` on hosted child contracts.
- `sign --dcp-runtime-bundle <zip>` writes the DCP runtime bundle with Studio's writer.
- `scan` reads each jar's packaged `META-INF/unfurl-config.yaml` schema; `runtime-bindings --component-config
  <claimUri>#<key>=<value|config://…|secret://…>` supplies the deployment layer, validated with DCP's schema validator;
  hosted bindings are `IN_PROCESS` with no endpoint.
- `emit`/`deploy --catalog <dir>` pass the catalog as `componentArtifactsPath` (required with hosted entries, refused
  without) and print `operatorDelivery=` per export.
- `plan` prints `hosted:`, `deployment keys:` and `companions missing:` lines; `verify --catalog` checks companion drift
  and prints each finding; `explain-deployment` prints `host=` and `companionArtifacts=`.
- `runtime-bindings` writes through DCP's `RuntimeBindingCodec`.
- Studio's tool gateway applies the same hosting rules: `fabric.runtime-binding-generate` (`catalogPath`,
  `componentConfig`) and `fabric.foundry-root-assemble` (`<root>/admitted/` through the emitter's overlay renderer, so
  `emitter-compose` is a compile dependency).
- Studio admits manifest-less jars with one `pom.properties` as companions (`StudioCompanionStore`, persisted
  `companionsByTenant`; `CATALOG_COMPANION_CONFLICT` on different bytes), keeps uploaded entries' hosting blocks,
  resolves companions at compile (`CATALOG_COMPANION_MISSING`), and adds `hosted-components.json` to compile
  diagnostics.
- Claim hash and `owner=` parsing delegate to DCP `ClaimHash.canonical` and `Dependencies.isExternallyOwned` /
  `ownerOf` (**done**).

**API documentation artifacts** (`HLD-api-documentation-artifacts.md`; **implemented**, Phase 3 of the API catalog
plan; tests in `FabricCliDocumentationArtifactsTest` and the Studio and CLI binding tests):

- `scan` verifies each claim's documentation shape with DCP's `ClaimValidator` (documentation codes only) and each
  `artifact_ref` with DCP's `ClaimArtifactValidator` over `PackagedArtifactStore.fromArchiveBytes`, the exact jar bytes it
  hashed. A failure is the skip reason `DOCUMENTATION_ARTIFACT_INVALID`, whose detail starts with the DCP code.
  `CLAIM_DOCUMENTATION_HINT_ONLY` is a scan-report warning; `fabric scan` prints every skip and warning.
- `sign --dcp-runtime-bundle` also writes `artifacts/sha256/<sha256>` for every referenced artifact, read again from the
  provider's jar and re-hashed (`BUNDLE_ARTIFACT_UNAVAILABLE` otherwise). Bytes are copied unchanged; a shared file is
  written once.
- `runtime-bindings` and `sign --dcp-runtime-bundle` resolve the contract's selections in `--catalog` with
  `SelectedCatalogEntries` (`CATALOG_ENTRY_MISSING`, `CATALOG_CLAIM_MISMATCH`). `runtime-bindings` always requires
  `--catalog`.
- `runtime-bindings` gives every HTTP-served provider an endpoint of `<base>/dcp/<capability>`.
  - `<base>` is `--service-base-url <claimUri>=<url>` (repeatable or comma-separated), otherwise the service the signed
    binding plan carries for that entry. Compile copies the catalog block's `binding.service_name` and `service_port` into
    the plan for a component placed in a containerized, Spring Boot or standalone shape (HLD-D §6.2b), and the deploy
    emitter renders that same plan entry, so endpoint and service agree (handoff test
    `FabricCliDocumentationArtifactsTest.bindingEndpointsNameTheEmittedServices`). With neither the run fails with
    `SERVICE_BASE_URL_MISSING`. A base URL for a claim URI outside the composition is `SERVICE_BASE_URL_UNKNOWN`.
  - `--flow-base-url` and `--foundry-base-url` remain as aliases on `urn:unfurl:flow:runtime` and `urn:unfurl:foundry`
    (`ServiceBaseUrls`); an alias and `--service-base-url` for one provider are refused.
  - The built-in `http://flow:8080` and `http://foundry:7979` defaults are gone: Flow and Foundry declare them in their
    catalog blocks.
  - An `external_protocol` provider gets the conventional `base_url_ref`, never a DCP URL.
- How a declared service runs (HLD-api-documentation-artifacts §4.1; HLD-D §6.2b; emitter HLD-E §4.0d):
  - The catalog block's `binding.readiness_path` and `composition_mount` (`path`, `env`, `include`, and the optional
    `config`/`secrets` operator mounts) are parsed into `BindingDescriptor.readinessPath` and
    `CatalogMetadata.compositionMount`.
  - `CatalogMetadata.serviceEndpoint()` copies them with the name and port into the plan's `ServiceEndpoint`.
  - Either declared without a service, or a malformed value, skips the entry as `MALFORMED_MANIFEST` naming the field.
  - `deploy`/`emit`/`stitch` take `--service-config <service>=<dir>` and `--service-secrets <service>=<dir>`
    (`ServiceMountOptions`, repeatable). These become `serviceConfigPath.<service>` and `serviceSecretsPath.<service>`
    on `local-compose`, and a malformed value is a usage error.
  - A `k8s` target receives `runtimeBindingPath`, `dcpRuntimeBundlePath` and `trustKeysPath` for its declared parts
    (`DeployCliSupport.withRuntimePaths`).
- With a `documentation.catalog` provider in the closure, `runtime-bindings` also writes `documentation_visibility` and
  `observation` into that provider's binding. The values come from `--documentation-visibility <file>`,
  `--documentation-visibility-default`, `--catalog-observation-interval-ms` and `--catalog-observation-max-backoff-ms`
  (`DocumentationOptions`). It first runs DCP's gap gate and fails with `DOCUMENTATION_GAP`, listing every gap. Without
  one, those options are refused (`DOCUMENTATION_SETTINGS_WITHOUT_CATALOG`).
- `fabric documentation-check` and Studio's `fabric.documentation-check` tool (Flowfoundry Step 18) take the
  `runtime-bindings` inputs, run the gap gate over the bindings that command would write (`DocumentationCheck`), and
  write `step-18-documentation-check-report.json`. The CLI exits 0 on `PASS` and 1 on `GAP`.

- Studio workbench support (P1; `LLD-fabric-studio-api.md`, *Layout state extension* and *Permissive trust policy
  warning*):
  - `StudioLayoutState` and `StudioLayoutStateRequest` carry the workbench view state.
  - `StudioLayoutRules` refuses a write with an unknown value or the retired `activeView` as
    `400 LAYOUT_STATE_INVALID`, and checks a snapshot's layout the same way.
  - `StudioDraftSession` derives `TRUST_POLICY_PERMISSIVE` from a blank `trustPolicyId`.
  - Tests: `StudioLayoutRulesTest`, plus the updated layout cases in `StudioCatalogServiceTest` and `StudioServerTest`.
  - The P2 read models are designed in the same LLD and built in slices. P2a to P2e are built.
- Studio workbench P2e (`LLD-fabric-studio-api.md`, *StudioOverlayAnnotations*, `resilience`):
  - `StudioOverlayProjector.RESILIENCE` annotates each grounded node's declared faults (DCP HLD-C2 A.10) and, for
    `parent_impact` `DEGRADED` or `BLOCKED`, the `CONTAINS` edge to its parent and the parent (`elementKind: EDGE`,
    id `RELATIONSHIP:from->to`). The view context carries each node's parent and label. Claims only.
  - Tests: the resilience cases in `StudioOverlayProjectorTest` (propagation, no parent, no faults, severity mapping)
    and the overlay cases in `StudioCatalogServiceTest` and `StudioServerTest`.
- Studio workbench P2d (`LLD-fabric-studio-api.md`, *Deployment Environments*, *StudioEmitPlanPreview*):
  - Deployment environments are tenant state (`environmentsByTenant`) with revision-checked CRUD routes; each holds a
    `DeploymentTarget` and the runtime-binding inputs, references only, checked on save.
  - `GET .../sessions/{id}/emit-plan?environment` runs the real `EmitPipeline.emit` in an owner-only temporary folder
    deleted in a `finally`: the record's signed envelope and profile, the DCP runtime bundle (`DcpRuntimeBundleWriter`),
    the bindings (`RuntimeBindingSetGenerator`), trust keys and hosted jars, threaded into the target by
    `EmitTargetInputs` (shared with `fabric deploy`). Answers are cached per record, environment revision and policy.
  - `RuntimeBindingInputs` reads binding inputs from a map for the environments and the binding tools alike.
  - Admission keeps admitted jars' bytes in the tenant's content-addressed artifact store, for hosted components.
  - The Security overlay adds "Identity in the needs"; `StudioCompileRecord` no longer has the never-set `bindingsHash`.
  - The generator's identity refusals now carry codes (`IDENTITY_BINDING_INCOMPLETE`, `IDENTITY_INPUTS_WITHOUT_IDENTITY`).
  - Tool: `fabric.emit-plan-preview`. Tests: `StudioDeploymentEnvironmentsTest` (revision checks, every problem with
    its path), the emit-plan cases in `StudioCatalogServiceTest` (each refusal in order, the real compose emit with
    bindings on their nodes, cache and environment-save invalidation, identity inputs without identity, folders
    deleted, persistence; a refusal from an outside input is never cached, and a changed trust-key folder renders
    again), `StudioPathFingerprintTest`, `EmitTargetInputsTest`, and the route and tool cases in `StudioServerTest`.
- Studio workbench P2c (`LLD-fabric-studio-api.md`, *StudioOverlayAnnotations*):
  - `GET .../overlays/{security,performance,compliance}?sessionId&view` returns `StudioOverlayAnnotations`: annotations
    on `/dynamic-dcp` nodes and overlay-level findings, compile-derived entries with provenance or left out as
    `staleSources`. `resilience` was added in P2e.
  - `StudioOverlayProjector` (one Strategy per overlay) reads the same `StudioViewContext` as the views (shared
    `viewContext`): Security pairs the A.9 auth ports with identity in the composition (enforced / trusted network);
    Performance reads child-contract timeouts; Compliance reads the decision audit, audit-event emitters, and the
    trust policy, which it always states as not applied while that gap stands. Runtime-binding facts arrive with P2d.
  - Tool: `fabric.overlay-annotate`. Tests: `StudioOverlayProjectorTest` (both identity paths), the overlay cases in
    `StudioCatalogServiceTest` and `StudioServerTest`.
- Studio workbench P2b (`LLD-fabric-studio-api.md`, *StudioViewProjection*):
  - `GET .../views/{flow,data,topology,runtime}?sessionId` returns `StudioViewProjection`, one `StudioViewSection` per
    section: items with their `/dynamic-dcp` node id and DCP source path, or the absent reason (never an empty list).
  - `StudioViewProjector` (one Strategy per view) reads the grounded claims (`catalogEntryForVisual`; an ungrounded node
    is a `CATALOG_ENTRY_NOT_ADMITTED` diagnostic) and, for data mappings and transports, the current compile record
    under the P2a freshness and consistency rules. The runtime view's verification is `verifyCompile`, reused.
  - Runtime bindings moved to P2d, with the emit plan. Tool: `fabric.view-project`.
  - Tests: `StudioViewProjectorTest`, the view cases in `StudioCatalogServiceTest`, the route and tool cases in
    `StudioServerTest`.
- Studio workbench P2a (`LLD-fabric-studio-api.md`, *Compile records and freshness*, *Structured match failures and
  trust rejections*, *Contract diff and verification*):
  - Each `COMPILED` compile appends a `StudioCompileRecord` to `StudioDraftSession.compileRecords` and returns it as
    `compileRecord`.
  - The compiled envelope, substrate profile and signed envelope are stored by SHA-256 in
    `StudioCompiledContractStore`: `studio-compiled/` beside the state file, one folder per tenant, written atomically
    and hash-checked on read.
  - Every read proves a record against its bytes (`StudioCompiledContractReader`): the envelope's canonical hash is
    `contractHash`, the profile's hash is the envelope's, and the signed envelope is for that contract; otherwise
    `COMPILE_RECORD_INCONSISTENT`. Snapshot import gives imported sessions no records.
  - `StudioCompileFreshness` is the one freshness rule (`CURRENT`, `COMPILE_REQUIRED`, `COMPILE_STALE`). The request
    policy arrives as `deploymentPolicy` and is hashed only by Fabric.
  - `verify.ContractDiffer` is the one diff. `fabric diff` prints it with unchanged output, and
    `GET .../sessions/{sessionId}/contract-diff` serializes it.
  - `POST .../sessions/{sessionId}/verify` verifies a record's signed envelope:
    - it uses the keys in `unfurl.studio.trust.keysDir` / `UNFURL_STUDIO_TRUST_KEYS_DIR` (`TRUST_KEYS_UNAVAILABLE`
      without them; `NOT_SIGNED` for an unsigned compile);
    - it checks catalog drift against the tenant's admitted catalog.
  - `NO_MATCH` keeps `details` and adds `reasons[]` and `trustRejections[]`, which `NoMatchExplanation` builds from the
    same causes.
  - Tool gateway: `fabric.contract-diff` and `fabric.contract-verify`.
  - Tests: `StudioCompiledContractStoreTest`, `StudioCompileFreshnessTest`, `ContractDifferTest`,
    `NoMatchExplanationTest`, the compile-record, diff, verify, record-consistency, snapshot-import and session
    `NO_MATCH` cases in
    `StudioCatalogServiceTest`, the filesystem `NO_MATCH` case in `StudioDeploymentServiceTest`, the route and tool
    cases in `StudioServerTest`, and the unchanged `fabric diff` output in `FabricCliDiffTest`.
  - `unfurl-deployment`'s `DeploymentPolicy` keeps `disallowedShapes` in declaration order, so the policy hash is the
    same in every JVM (HLD-D §5.3).

## Build Outputs

Typical contract flow outputs:

```text
root DCP contract YAML
compiled substrate profile YAML
signed/frozen root DCP handoff
support artifacts such as signed compiled envelopes and DCP runtime bundles
diagnostic artifacts such as compiler envelopes and response snapshots
deployment plan output
```

The substrate profile hash is embedded in the compiled support envelope. The default signed handoff covers the root DCP
contract; Fabric support artifacts carry the resolved binding plan when downstream Fabric tooling needs it.
The packaged Studio/CLI jar must also include the runtime deploy-emitter provider modules needed by the bundled
deployment target presets, and the shade step must merge `META-INF/services` entries so `fabric emit` can discover
`local-compose`, `k8s` and `remote` backends through the deploy-emitter SPI. `remote` (the `remote` preset) renders
`REMOTE_MICROSERVICE` and `MANAGED_EXTERNAL_ADAPTER` entries, such as the identity provider component
(HLD-needs-driven-identity), so a composition that mixes containers with an external adapter is emitted with
`fabric deploy --targets <container-target>,remote` (HLD-E1 stitching).
For local Flowfoundry compose emits, the CLI must pass the `--trust-keys` directory through to the
target options as `trustKeysPath` so the deploy emitter can copy public DCP verification keys into
the Flow deployment root and wire `UNFURL_DCP_TRUST_KEYS_DIR` for runtime child-contract hydration.

## Studio Container

The repository also ships a dev/lab container for the Studio server:

```bash
docker build -t ghcr.io/unfurlsystemslab/unfurl-fabric-studio:0.1.0-snapshot .
docker run --rm -p 7878:7878 ghcr.io/unfurlsystemslab/unfurl-fabric-studio:0.1.0-snapshot
```

The image runs the shaded `unfurl-fabric-studio-server.jar`, binds to `0.0.0.0:7878`,
and keeps mutable Studio state at `/opt/unfurl/fabric/state/studio-state.json`. Product secrets and
cross-product endpoints stay externalized through environment variables such as
`UNFURL_FOUNDRY_DCP_ENDPOINT`; the image does not bake in Foundry, Flow, provider keys,
tenant catalogs, or deployment roots.

## Test Expectations

Composite source/release/binding storage follows `LLD-composite-artifact-storage.md`. Its Repository port and filesystem
Adapter live under `com.unfurl.fabric.assembly`; CLI adapters reuse DCP signing/validation and existing catalog, needs,
compiler, and runtime-binding formats. Test publication, offline verification, immutable retries/collisions,
signature/hash tampering, closure validation, binding isolation, and path containment. Generated local repositories
belong outside publisher source (or under ignored `target/` directories).

Tests cover:

- CLI compile, dry-run, sign, verify, explain, diff, emit, deploy, and apply flows.
- Ambiguous candidate behavior.
- Substrate profile determinism and secret exclusion.
- Studio API record round trips and route behavior.
- Foundry-compatible Studio tool gateway route behavior for HTTP authoring tools.
- Tenant file registry and session-history behavior, including catalog file version selection and tenant isolation.
- Dynamic DCP projection, layout, catalog, and session behavior.
- Deployment policy and shape resolution.
- Fabric-to-Flow integration scenarios.

When changing API records, run Fabric tests and the UI validation client tests if route or JSON shape changes cross into `unfurl-ui`.

## GitHub Packages

This repository participates in the `UnfurlSystemsLab` private Maven package chain.

- Publish: GitHub Actions verifies this repository, then dispatches `UnfurlSystemsLab/unfurl` `publish-lab-maven.yml` with `publish_scope=changed`; the root aggregator publishes this repository's Maven artifact to `https://maven.pkg.github.com/unfurlsystemslab/unfurl` using Maven server id `github`.
- Consume: this repository resolves internal `com.unfurl...` artifacts through `https://maven.pkg.github.com/unfurlsystemslab/*`.
- Credentials: local and CI Maven settings must provide server id `github`; use `CI_REPO_TOKEN` or a PAT with `repo`, `workflow`, `read:packages`, and `write:packages` for central Lab package dispatch/publish and cross-repository private dependency reads.
- Component CI must use `CI_REPO_TOKEN` for internal package reads and root workflow dispatch; it must fail before Maven verify when that token is unavailable rather than falling back to the repository-scoped `GITHUB_TOKEN`.
- Bootstrap order: publish all runtime/library dependencies through `unfurl-deploy-emitter` and `unfurl-foundry` before publishing `unfurl-fabric`; publish advisor artifacts after Fabric.

## Studio published-release fork
Reuse AssemblyStorageService verification and artifact admission; add tenant-approved release listing and atomic draft fork routes, persisted source/pin provenance and restored needs. Test tamper refusal, unknown tenant/release, destination conflict, persistence/restart and editable unsigned membership.

## Studio release extraction into the current draft [proposed]
Built after DCP HLD-C2 A.15 and Fabric's A.15 composer (ADR-003, step 2). Design: `LLD-fabric-studio-api.md`,
*Published assemblies: extract into the current draft*, and `LLD-composite-artifact-storage.md`, *Grouping releases*.
Reuse the fork's release verification, artifact admission, effective-pin replay and rollback; add no second admission
path.

- **fabric-contract.** Add `CompiledContract.groups`, with its codec and canonical bytes. An envelope without groups
  keeps its canonical bytes, so existing signed envelopes and releases still verify.
- **Storage.**
  - grouping-release publication and verification checks;
  - `source/groups/` payloads;
  - `assembly-publish --groups`.
- **Studio.**
  - extraction, upgrade, differences and `REMOVE_GROUP`;
  - the group rules on component intents;
  - replay of the group records in the projection and in compile;
  - the group projection node;
  - compile's group record and the group claim support artifacts;
  - the TypeScript client mirror and its tests.
- **Tests: extraction.**
  - extracting a grouping release into a draft that already has components;
  - refusing a release published before grouping releases (`RELEASE_NOT_GROUPABLE`);
  - an A.2 clash, including the same artifact, and its `omitMembers` fix;
  - an omitted optional member served from outside the group;
  - refusing removal of a required member;
  - a capability that only a hidden member offers, reported as `CAPABILITY_NOT_EXPOSED`.
- **Tests: upgrades and groups.**
  - an upgrade with every outcome (`KEPT`, `SUPERSEDED`, `MEMBER_REMOVED_BY_RELEASE`, `NOW_REQUIRED`,
    `SELECTION_DROPPED`), and a downgrade;
  - the differences view;
  - groups three levels deep: extracted, upgraded at depth two, and republished as a release that carries them;
  - a nested hidden capability: an optional nested group hides a member's capability. A component outside that group,
    in the enclosing group or elsewhere in the draft, needs it and is refused `CAPABILITY_NOT_EXPOSED`, both before
    the nested group has entered and after another binding brought it in. Binding the nested group's exposed
    capability brings it with its required members, and, three levels deep, every group above it.
- **Tests: state and agreement.**
  - a snapshot round trip and a restart;
  - rollback on a persistence failure;
  - projection and compile agreeing on membership;
  - authorization with Studio membership enforcement on, and on the trusted-network path.

# Studio signing-key ownership

The Studio application layer owns a signing-key repository port returning the existing Fabric/DCP signer. Its file
adapter generates P-256 keys and persists tenant-scoped PKCS#8/X.509 material in `studio-signing/` beside Studio state,
with owner-only filesystem permissions. HTTP adapters expose status, generation and explicit fingerprint trust
approval under the existing tenant access policy. No UI key is included in snapshots, diagnostics, exports or logs.
An ephemeral Studio cannot provision a key: durable state is required. Configured host keys and trust retain priority.

## CLI/Studio deployment sequence (D-SEQ)

Follow `../../unfurl-deployment/docs/LLD-deployment-lifecycle.md`, D-SEQ. Studio exposes tenant-scoped runtime ZIP upload and hash-pinned environment input references plus typed per-service runtime settings. Compose packages read-only inputs inside the manifest tree, validates images/configuration and waits for startup. Apply and observed health remain separate. Existing signed identity enforcement and secret ports are unchanged. No CLI shell invocation or arbitrary executable adapter is accepted.

## Kubernetes lifecycle D-K8S

Follow the D-K8S contract in `../../unfurl-deployment/docs/LLD-deployment-lifecycle.md`: retained target/digest, source-pinned asynchronous actions, stable ownership and optimistic resource preconditions. UI offers validate, live inspect, stop, resume and owned-resource removal only when advertised. Kubernetes manifest/apply providers own concrete operations; Fabric and core remain protocol neutral.


## Functional tests D-FT

Follow `../../unfurl-deployment/docs/LLD-deployment-lifecycle.md`, D-FT. Studio offers a scoped
HTTP-suite editor/import, explicit Run acknowledgment, cancellation and durable per-case results.
Fabric pins suite/source identities and reuses worker authorization and deployment serialization.
The worker resolves platform service aliases and credentials, observes deployment drift and runs
bounded HTTP assertions behind the neutral FunctionalTestRunner port. No health-check substitution,
raw response disclosure, arbitrary executable upload or automatic replay is allowed.

The execution-host functional observer reuses emitter-k8s K8sCommands at compile scope; this concrete integration remains in fabric.deploy, outside neutral deployment core. Preflight failures are FAILED; post-dispatch interruption remains UNKNOWN until destination evidence or explicit operator acknowledgment.
