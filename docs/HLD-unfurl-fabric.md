# HLD: Unfurl Fabric

`unfurl-fabric` is the design-time compiler and Studio API host for Unfurl. Its job is to turn component claims, operator needs, trust rules, and deployment constraints into a deterministic composition contract that can be signed, verified, explained, and emitted for deployment.

## Responsibilities

Studio's deployment host reuses the target-kind adapter contracts in
`unfurl-deployment/docs/design.md`. Deployment machinery is installed by the platform and never
added to the application's component catalog. Signed application compilation remains distinct from
durable environment apply operations. An environment may select an operator-installed execution
worker profile through the neutral `DeploymentWorker` port. The initial authenticated worker uses
the same absolute shared workspace; it is not arbitrary remote file delivery or cloud provisioning.
Studio has no Docker socket in this topology. Worker transport authentication is mandatory,
independent of optional application identity in the signed contract.

- Scan component artifacts into a catalog of DCP-backed claims.
- Match declared needs against catalog offers and dependencies.
- Score and select valid composition candidates.
- Resolve deployment shapes from component claims, substrate support, trust policy, and deployment policy.
- Derive the substrate profile required by the chosen contract.
- Compile, sign, verify, diff, explain, and emit contracts.
- Serve Fabric Studio HTTP endpoints for catalog browsing, authoring, shared draft sessions, layout state, dynamic DCP projection, and deployment resolution.

## Non-Responsibilities

Studio may provision runtime deployment secrets through the substrate `SecretResolver` port, scoped by tenant and
deployment environment. Its local adapter encrypts values outside state/snapshots and returns availability only.
Local Compose apply resolves the emitted manifest's requested names into a private temporary env file, removed after
apply. Provisioning never starts workloads; runtime apply remains the deploy-emitter backend's responsibility.

- Running production component workloads.
- Owning the browser UI; Studio UI lives in `unfurl-ui`.
- Hosting the AI model runtime for authoring. Fabric delegates authoring to Foundry over DCP when `UNFURL_FOUNDRY_DCP_ENDPOINT` is configured.
- Treating operator layout as validity. Layout state is presentation state only.

## Main Subsystems

| Package | Purpose |
|---|---|
| `com.unfurl.fabric.catalog` | Scans component artifacts and parses catalog manifests. |
| `com.unfurl.fabric.needs` | Reads operator needs and capability requirements. |
| `com.unfurl.fabric.matcher` | Builds and scores composition candidates. |
| `com.unfurl.fabric.compile` | Produces compiled contracts and decision audit metadata. |
| `com.unfurl.fabric.substrate` | Derives substrate requirements and excludes secret-like material. |
| `com.unfurl.fabric.trust` | Applies trust policy and rejection classification. |
| `com.unfurl.fabric.verify` | Checks signed contracts and catalog drift. |
| `com.unfurl.fabric.cli` | Provides command-line operations for local and CI workflows. |
| `com.unfurl.fabric.studio` | Hosts Studio state, catalog visuals, session collaboration, and HTTP API records. |

## Core Flow

1. Catalog scan reads component artifacts and produces content-pinned catalog entries. A claim is always the one read from its artifact (DCP HLD-C §3.10): Studio upload admission takes the jar bytes, never a detached claim document, pins the SHA-256 it computes from those bytes, and persists the manifest text it read so restart, snapshot, compile, and deployment resolution use that exact claim and its `catalog.component_shape_profile`. Compilation is the only step that narrows or binds a claim; Fabric never rebuilds a claim from visual metadata. Every catalog entry carries the claim read from its artifact: Fabric ships no built-in or demo entries, and visual metadata only decorates an entry that exists.
2. Needs loading parses the required capabilities and constraints. Every capability in the needs is mandatory: one that
   no allowed catalog entry satisfies fails planning and compilation with its reason (not in the catalog, offered only at
   other versions, without the required offer details, or only by trust-rejected entries) and the fix, and an invalid
   candidate reports each distinct conflict, including a selected component's unmet claim dependency with the component
   named (`NoMatchExplanation`; HLD-needs-driven-identity §3). Identity is one such capability: a composition has
   authentication and authorization exactly when its needs require `identity-context` (HLD-needs-driven-identity).
   Studio renders these same reasons as guided-fix cards. An applied fix is an ordinary Studio intent that Fabric
   re-validates, never a default that Fabric or Studio binds on the operator's behalf, and validation is identical for
   every user, preset, and view (`unfurl-ui/docs/LLD-unfurl-studio-visual-composition.md` §19A).
3. Matching creates composition candidates and validates dependency bindings. Dependencies marked `owner=host`, `owner=fabric`, `owner=customer-controlled`, or a concrete customer owner such as `owner=customer-idp` are external runtime/profile bindings, not peer catalog gates. The binding must still be preserved in the candidate audit and deployment handoff so production packaging can require the real customer system.
   Optional dependencies (a claim's `dependencies.optional`, DCP HLD-C v0.2 §3.4) never gate a candidate: a composition
   without a provider for one is valid, and the component runs without it. When a selected component does provide one, it
   is an ordinary edge: it appears in the candidate audit's dependency bindings and in `neededBy` (step 7) exactly as a
   need would. Fabric doesn't add a provider because a claim lists it as optional, just as it doesn't for needs; the
   operator's needs decide. For example, Flow lists Foundry's `agent.run` and `tool.call` as optional, because Flow
   depends on Foundry and never the reverse: needs with `workflow.execute` alone select Flow without Foundry (a
   `flow-only` assembly), needs that also ask for `agent.run` bind Flow to Foundry and record Flow in the `agent.run`
   child contract's `neededBy`, and needs with `agent.run` alone select Foundry without Flow (a `foundry-only`
   assembly), since Foundry declares no dependency on Flow. An unprovided optional dependency is reported in the plan
   output as informational, never as a conflict.
   Optional dependencies are not substrate requirements: a `substrate=true` qualifier is honoured only under `needs`.
   Refusal alignment: a concern one selected component refuses becomes required (some selected component must offer a capability of that exact name) when the needs list it under `refusalExpectations`, or when another selected component's peer dependency (a need, not an optional dependency) names it as its capability, that is the part of the dependency URI before `@` and `?`. Matching is exact, never a substring, so a dependency such as `oidc.identity-provider@v1` does not make Foundry's refused `identity` concern required. Externally owned dependencies never make a concern required, because the customer system they name is bound outside the catalog.
   One component per identity (DCP HLD-C2 A.2): a candidate that selects two components whose claims share an
   `identity.uri`, whatever their versions or artifacts, is invalid with a `COMPONENT_IDENTITY_AMBIGUOUS` conflict
   (one artifact selected under several catalog aliases is one component, not two)
   naming the identity and both components. It is a conflict, never an ambiguity resolved by selection, because both
   are the same provider. Studio refuses the second such component when it is added (LLD-fabric-studio-api).
   Identity coverage: when a selected component offers `identity-context`, every selected component whose claim
   declares an authentication port must be able to verify tokens (`JWT` or `OIDC`) and depend on `identity-context`;
   otherwise the candidate is invalid with `IDENTITY_UNSUPPORTED` (HLD-needs-driven-identity §2a). A component
   without an authentication port is not checked.
   A dependency's `deployment_shape` qualifier (DCP HLD-C2 A.5.1) never changes matching: it is allowed only on an
   externally owned dependency and narrows the shapes in which the customer binding applies. Gap: Fabric does not yet
   require any customer-owned dependency's runtime binding at deployment, shaped or not; that requirement, filtered by
   each component's resolved shape in the binding plan, is a separate change (it also covers Foundry's profile-bound
   needs, Foundry HLD-runtime-configuration-from-composition).
4. Selection either chooses the single valid candidate, applies explicit `--select`, or requires `--auto-select-best` when candidates are ambiguous.
5. Deployment resolution selects supported runtime shapes and records rejected shapes. Product runtimes such as Flow and Foundry must resolve from their catalog `component_shape_profile`; substrate libraries and adapters may resolve in-process when they are bundled inside those product runtimes.
   [proposed] A component whose catalog block declares `hosted_activation` is admitted at runtime by a selected service
   through DCP's in-process component host. Resolution then also places it on a host (policy-named, or inferred only
   when unambiguous), compile writes that host as the consumer party of its child contracts and freezes its companion
   artifacts, and emit delivers an admitted-component overlay. Design: `HLD-in-process-component-hosting.md`.
6. Substrate profile derivation emits the required runtime profile without secret values.
7. Compilation writes a light unsigned root DCP contract, the substrate profile, and support/diagnostic compiler
   envelopes. Each child contract's metadata records `neededBy`: the sorted claim URIs of the other selected components
   whose claims depend on its capability, through a need or an optional dependency, so later steps (for example identity audience coverage,
   HLD-needs-driven-identity §5) read that fact from the signed contract. The full `CompiledContract` remains useful for Fabric explain/replay tooling, but it is not the default
   deployment handoff.
8. Signing freezes the root DCP contract as the primary signed handoff artifact. When downstream Fabric tools still need
   selection audit, binding plan, or child-contract closure, Studio also emits a signed compiled-envelope support
   artifact. [proposed] Studio and the CLI (`sign --dcp-runtime-bundle`) share one writer for the DCP runtime bundle of
   individually frozen child contracts (`HLD-in-process-component-hosting.md` §7).
9. Verification checks signature, catalog drift, and trust keys.
10. [proposed] Export can also carry the configuration a deployment's components authored through their own UIs
    (for example Foundry's created agents): read from a deployment through the components' own API, stored as a signed,
    hash-pinned configuration export beside the contract, and seeded by each component at its first start. Design:
    `HLD-authored-configuration-export.md`.

## Studio Flow

Fabric Studio uses `StudioServer`, `StudioTenantHandler`, `StudioAuthoringHandler`, and `ResolveDeploymentHandler`.

The Studio API is intentionally lightweight and currently built on `com.sun.net.httpserver.HttpServer`, not Spring MVC. Route contracts are represented by Java records in `com.unfurl.fabric.studio` and mirrored in the TypeScript client under `unfurl-ui/packages/fabric-validation-client`.

Studio state is tenant and assembly scoped. Draft sessions support intent history, collaborator heartbeat, compile, layout persistence, dynamic DCP projection, and server-sent event updates. Event transport can be in-memory, Redis, or Kafka depending on `StudioMicroserviceConfig`.

Studio also owns a tenant-isolated file registry read model for operator-visible inputs and generated artifacts. The
registry is shaped as two database tables even when the local development server persists it through `StudioStateStore`:
`studio_files` stores immutable file versions (`file_id`, `tenant_id`, `logical_file_id`, `version`, `file_name`,
`file_title`, `file_path`, `file_type`, `media_type`, `sha256`, `created_at`) and `studio_session_files` links those
files to a `session_id` or correlation id for history. Catalogs are first-class file versions, so a new draft can bind
to a selected tenant catalog file instead of relying on whatever catalog response the browser last cached. Sessions use
the selected catalog file id and resolved catalog hash as provenance, and historical sessions are shown by tenant with a
display name derived from the draft/catalog title unless the caller supplies a title.

Dynamic DCP has two read-model modes. Catalog mode is available when no draft session is supplied and is used only for catalog browsing or preview guidance. Draft-session mode is authoritative for Studio composition inspection: it replays the accepted session intent log to derive the same catalog-entry inventory that compile uses, grounds those entries in the tenant catalog, and projects only that draft inventory.

[proposed] Studio's views and perspective overlays read the same draft-session inventory through typed view, overlay,
emit-plan, contract-diff and verification read models (`LLD-fabric-studio-api.md`, "Views and Overlays"). Fabric reads
every claim field they carry from the grounded claim. Studio never parses claim YAML, and none of these read models is a
validity source.

## Architectural Invariants

Reusable composite sources, immutable signed releases, and environment-specific binding revisions are separate storage
domains. Fabric exposes a repository port with a local filesystem adapter; publication retains existing DCP contracts
and compiler output rather than inventing executable release contracts. See
`HLD-reusable-composite-dcp-contracts.md` and `LLD-composite-artifact-storage.md` for identity mapping, storage paths,
signing, validation, and CLI lifecycle. The source publisher and deployment owner may use different signing keys.

- Contracts are deterministic for the same inputs.
- Contract validity comes from catalog claims, needs, trust policy, substrate support, and deployment policy.
- Signed root DCP contracts are the handoff artifact; support and diagnostic artifacts must not change validity.
- Catalog entries and claims are content pinned.
- Studio file rows are tenant isolated and immutable by version; session-file links must include the same tenant id as
  the referenced file.
- Ambiguous selection requires an explicit operator or CLI choice.
- Studio endpoints are development-oriented unless surrounded by an authenticated deployment boundary.

# Studio-managed signing keys

Studio may provision a tenant signing identity through a signing-key repository port. The filesystem adapter stores
private material outside Studio snapshots and exports, in owner-restricted storage beside the state file. The existing
DCP signer remains the only signing implementation consumed by compile and emit. Operator-provided host keys take
precedence; the UI cannot replace them. Provisioning and trust approval are distinct explicit operations. A generated
key is not trusted until its public fingerprint is approved; approval applies only to that tenant and does not change
an operator-configured trust directory. No private material is returned to the browser.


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
