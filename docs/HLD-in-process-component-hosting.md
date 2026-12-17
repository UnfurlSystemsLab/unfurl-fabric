# HLD: Composing components hosted in-process by a selected service

Status: **implemented** (§3 to §10, CLI and Studio). This is Fabric's side of DCP's in-process component host
(UnfurlSystemsLab/unfurl-dcp#20: HLD-C §6.1 and the Java LLD *In-Process Component Host*). Foundry's side is
UnfurlSystemsLab/unfurl-foundry#17. Placement belongs to `unfurl-deployment` (HLD-D §6.2a) and the emitted overlay to
`unfurl-deploy-emitter` (HLD-E §4.0b); this HLD defines what Fabric needs from them.

## 1. Problem

The Kotak Neo read adapter is the example. Its claim offers `portfolio.holdings.list`, `portfolio.mtf-holdings.list`
and `gtt.instructions.list`, binds `IN_PROCESS`, and needs seven `owner=host` ports. Fabric compiles
`needs/foundry-kotak-neo.yaml` today, but a host following DCP HLD-C §6.1 would refuse the result:

| DCP host rule | What Fabric produces today | Refused with |
|---|---|---|
| Pins cover the whole runtime artifact set (rule 2) | `artifactSha256` for `kotak-neo-core` only. Its HTTP and Foundry modules and Jackson are unpinned. | `COMPONENT_DEPENDENCY_MISSING` |
| The consumer is the host (rule 7) | Every child contract's consumer is `urn:unfurl:host@0.0.0` (`HostOwnerMeta` default, CLI and Studio). | `CONSUMER_MISMATCH` |
| Signed child contracts reach the host | Only Studio writes individually frozen child contracts (`dcp-runtime-bundle.zip`); the CLI cannot. | nothing to load |
| The runtime binding carries what the component requires | A generic `endpoint_ref` and a development `base_url` (`http://foundry:7979/dcp/<capability>`), and none of the component's configuration (Kotak: its account alias and session reference). | Kotak's factory denies (`KotakInvocableFactory:41`); under DCP rule 8, `CONFIG_REQUIRED_MISSING` |
| The host receives the pinned jars, contracts and bindings | `emit` mounts the operator's Foundry root only. | nothing to load |

Two rules DCP now owns, the canonical claim hash and the `owner=` qualifier, were private to Fabric; they now
delegate to DCP (§9, done).

## 2. Scope

**In scope:** marking which components are hosted and by what; companion pins; host placement and consumer authoring;
component configuration references in runtime bindings; signed child contracts from the CLI; overlay emission; verify,
plan and explain output; delegating to DCP's shared rules.

**Out of scope:**
- How a host loads, checks and admits a component. That is DCP's, and Fabric adds no second check.
- Components with no activation, such as the embedded substrate combinations. They compile exactly as today, with the
  `HostOwnerMeta` consumer.
- Any Fabric→Flow or Foundry→Flow edge.

## 3. Catalog: who is hosted, by what, with which artifacts  (implemented)

Both blocks are **catalog metadata**, not claim content: they live in `META-INF/unfurl-catalog.yaml`'s `catalog` block
next to `artifact`, `binding` and `lifecycle`, so they change the artifact hash but never the claim hash.

**A hosted component** declares how it can be hosted and its runtime closure:

```yaml
catalog:
  binding: { default_mode: IN_PROCESS, supported_modes: [IN_PROCESS] }
  hosted_activation:
    registrar_shapes:                 # registrar shapes its DCP ComponentActivation supports
      - com.unfurl.foundry.substrate.offers.ToolCapabilityRegistrar
    companions:                       # every other artifact it needs at runtime (DCP decision D1)
      - com.unfurl.adapters.kotak:kotak-neo-http:0.1.0-SNAPSHOT
      - com.unfurl.adapters.kotak:kotak-neo-foundry:0.1.0-SNAPSHOT
      - com.fasterxml.jackson.core:jackson-databind:2.17.2
      - com.fasterxml.jackson.core:jackson-core:2.17.2
      - com.fasterxml.jackson.core:jackson-annotations:2.17.2
      - com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
```

The component's build writes `companions`: its runtime dependency closure, minus what the host supplies. The host
supplies the shared APIs themselves (DCP's base `SharedApi`, `unfurl-dcp` and `unfurl-substrate`, plus each registrar
shape's API, for Kotak `foundry-substrate-*`) and everything that enters the closure only through them, because shared
classes resolve their own dependencies in the host. Kotak's Maven closure has 20 artifacts. DCP and substrate bring in
semver4j, Hibernate Validator, Jakarta Validation, JBoss Logging, SnakeYAML, classmate and the Jackson YAML module, and
the host supplies those. What remains is the six companions above: its HTTP and Foundry modules, and the four Jackson
artifacts its own code imports.

**A host** declares the registrar shape it admits components with and the extra packages it shares:

```yaml
catalog:
  component_host:
    registrar_shape: com.unfurl.foundry.substrate.offers.ToolCapabilityRegistrar
    shared_api_prefixes: [com.unfurl.foundry.substrate.]   # in addition to DCP's base SharedApi
```

Foundry's runtime `SharedApi` (Foundry LLD) must equal DCP's base set plus these prefixes, and a Foundry test checks
it. Fabric uses the declaration only to fail early. The host enforces it at runtime.

**Companion resolution (scan).** Jars in the catalog folder without a catalog manifest are indexed as companion
candidates by the Maven coordinates in their `META-INF/maven/*/*/pom.properties`, and hashed. They are not selectable
entries, and `scan` reports them as `companions=N`, not as `skipped`. Resolution never depends on scan order:

- **One coordinate set per jar.** A jar with exactly one `pom.properties`, complete with `groupId`, `artifactId` and
  `version`, is indexed under it. A jar with none, with several (a shaded jar, counting incomplete files too), or whose
  only one is incomplete, is not a companion candidate and is listed with that reason. It can never satisfy a companion
  by accident.
- **Identical bytes are one artifact.** Several jars with the same coordinates and the same SHA-256, such as a copy
  under another file name, are deduplicated. The index keeps one entry and lists every path.
- **Different bytes are a conflict.** Same coordinates with different SHA-256, as a rebuilt `-SNAPSHOT` can produce,
  is `CATALOG_COMPANION_CONFLICT`. The diagnostic names every conflicting file with its hash. Neither jar is chosen:
  every entry whose `hosted_activation` names those coordinates becomes not selectable, and `compile` refuses with the
  same code. The fix is to remove the stale jar, after which the scan is unambiguous again.
- **Missing.** A `hosted_activation` naming a companion the catalog lacks makes that entry not selectable, with
  `CATALOG_COMPANION_MISSING` naming the coordinates.

Both diagnostics are shown by `scan`, `plan` and Studio admission and are never dropped silently.

**Implementation (CLI scan).**
- `CatalogScanner` offers every manifest-less jar to `CompanionIndex`.
- `Catalog.companions()` is the resulting index; `scan` prints `companions=N`.
- A hosted entry whose companions are missing or conflicting is reported as `SkippedEntry` reason `COMPANION_UNRESOLVED`, with the detail starting with the code, and is left out of the catalog.
- Each selectable hosted entry carries its resolved companions (`CatalogEntry.companions()`), so `compile` and `emit` read them without the catalog.
- The two catalog blocks are `CatalogMetadata.hostedActivation`/`componentHost`, null when absent.
- Coordinates are read by one public reader, `CompanionCoordinates.read(jarBytes)`, shared by the scan and Studio.

**Studio tool gateway.** The agent-driven deployment steps follow the same rules: `fabric.runtime-binding-generate`
takes `catalogPath` and `componentConfig` and shares the CLI's rule, and `fabric.foundry-root-assemble` writes the
admitted overlay into the Foundry root it builds (`LLD-fabric-studio-api.md`, *Tool gateway*).

**Implementation (Studio admission).** Studio admission accepts companion jar uploads by bytes, like component jars,
and applies the same rules:
- A `.jar` upload with no `META-INF/unfurl-catalog.yaml` and exactly one `pom.properties`, a complete one, is a companion
  (`StudioClaimAdmissionValidator` returns a companion validation). Any other manifest-less jar is still refused, now
  saying it is neither a component nor a companion candidate.
- The bytes go to `StudioCompanionStore`, a tenant-scoped, content-addressed, write-once Repository
  (`<state dir>/studio-companions/<tenant>/<sha256>.jar`; a per-process temporary directory for an in-memory Studio,
  whose state is not persisted either). A `StudioCompanionRecord(coordinates, sha256, fileName)` is kept per tenant in
  `StudioStateStore.State.companionsByTenant`, so it survives restarts.
- Re-uploading identical bytes is idempotent. Different bytes under coordinates already admitted for the tenant are
  refused with `CATALOG_COMPANION_CONFLICT`, naming the stored file and its hash; the stored companion is kept.
- The admission result is `VERIFIED` with entry id `companion:<coordinates>` and no claim hash; companions never
  appear in the visual catalog, because they are not composable.
- An uploaded component keeps its full catalog metadata (`ParsedManifest.metadata()`), `hosted_activation` and
  `component_host` included, so Studio places hosted components exactly as the CLI does.
- At compile, a hosted entry's `hosted_activation.companions` are resolved against the tenant's records
  (`CompanionArtifact` with the stored path, so the shared-API check reads the bytes). A missing one fails compile with
  `CATALOG_COMPANION_MISSING`, naming the coordinates. Companions uploaded after the hosted component are picked up at
  the next compile.

## 4. Placement and consumer authoring (DCP decision D3)  (implemented; 4.1 to 4.3 added 2026-12-17)

**Placement** is part of deployment resolution (HLD-D §6.2a). After shapes are chosen, each entry with
`hosted_activation` whose shape is in-process gets a host:

1. The operator may name one in the deployment policy, with components as `groupId:artifactId`:
   `componentHosts: { com.unfurl.adapters.kotak:kotak-neo-core: com.unfurl.foundry:unfurl-foundry }`. A host outside
   the composition, such as the operator's own application, is named as
   `{ external: { claimUri, claimVersion } }`. There is no placeholder.
2. Otherwise Fabric infers the host only when exactly one selected entry has a `component_host` whose `registrar_shape`
   is among the component's `registrar_shapes`, and that entry's shape is a service shape.
3. Otherwise resolution fails, naming the component and candidates: `HOST_PLACEMENT_MISSING` (none),
   `HOST_PLACEMENT_AMBIGUOUS` (several), or `HOST_PLACEMENT_INVALID` (the policy names a non-candidate). This mirrors
   the ambiguous-compile gate: Fabric never picks silently.

`BindingPlanEntry` records the result as `host` (a component id, or an external claim identity). It is empty for every
other entry, and empty fields stay out of canonical bytes, so existing contracts keep their bytes.

**Consumer authoring (compile).** `ContractCompiler` writes a hosted component's child contracts with the host as
consumer party: the hosting entry's packaged claim identity (Foundry: `urn:unfurl:foundry@0.1.0`) or the policy's
external identity. All other child contracts keep the `HostOwnerMeta` consumer. Because DCP's
`RuntimeBindingValidator` already requires a binding's consumer instance to equal the contract's consumer party,
runtime bindings follow automatically.

### 4.1 One contract per edge (decided 2026-12-17; implemented)

DCP HLD-C §6.1's rule 7 amendment makes a contract's consumer the component whose need it satisfies, and one offer
that several components need has one contract per consumer (DCP HLD-C §6.1, *one contract per edge*; HLD-C2 A.15).
`ContractCompiler` therefore writes, for each offer of each selected entry:

| Contract | When | Consumer party |
|---|---|---|
| **component edge** | for each other selected entry whose claim depends on the capability, through a need or an optional dependency at any owner marker (exactly the entries in `neededBy`) | that entry's packaged claim identity |
| **root** | when the capability is one of the composition's needs (required or optional), or when no selected entry depends on it; except when that consumer is itself one of the dependents, whose component edge already serves it (a second contract for one offer and consumer would be refused by DCP) | the host when the provider is placed on one, otherwise the `HostOwnerMeta` consumer, as before |

So an offer one component needs has one contract naming that component; an offer that the composition asks for and
two components need has three. Every contract keeps the offer's binding (`consumer_need` and `provider_capability`
are the capability), its pins and its `neededBy`, which stays the general fact "which selected components depend on
this capability" on every contract of the offer, so the identity rule reads the same record from each (§4.3). A
component edge's id hashes its consumer as well; a root contract's id seed is unchanged.

A composition in which no selected entry depends on another's offer compiles exactly as before.

**Readers first (review, 2026-12-17).** Every component that reads the signed set sees all of these contracts, not
only its own. A reader that keeps one contract per provider offer would keep whichever consumer's contract came last:
Flow's `InMemoryProfileContractStore` keys by provider and capability. A reader that presents an offer without a
consumer can then register an edge compiled for another component: Flow's `DcpDeploymentHydrator`. So per-edge output
ships only after the readers select by consumer. That is Foundry `HLD-runtime-configuration-from-composition` §9a:
step 3, readers by consumer, merges before this step. Until then the per-edge compiler is built and reviewed, but not
merged. DCP's in-process host already selects by consumer, and `ContractStore.findAllByProvider` gives every reader
the same way to do it (unfurl-dcp#37).

### 4.2 Placement of a component edge

For a component edge whose provider is placed on a host (§4), the consumer must run in that same host: it is the
host's own entry, or an entry placed on the same host (the same internal host, or the same external identity). DCP
hands the provider to the consumer in-process, as a port (DCP Java LLD, *Co-hosted providers*). A consumer placed
anywhere else, or one that is a service of its own, cannot reach an in-process provider, and compile refuses with
`HOST_PLACEMENT_INVALID: <provider> is in-process on <host> but its consumer <consumer> runs <where>`, listing every
such edge. Reaching a hosted provider from another process is a served binding through its host, which comes with the
host publishing its children's capabilities (HLD-C2 A.15 `exposes`; Foundry `HLD-runtime-configuration-from-composition`
build order, step 6); until then the placement must keep them together.

### 4.3 Effects inside Fabric

- **Identity.** The identity provider's offer gets one contract per protected service and one for the composition's
  need. Every identity contract carries the same `neededBy`, and `runtime-bindings` writes the same identity values to
  each binding; `IdentityBindingRule` checks each. A host reads them with DCP's `IdentityBinding.from`, which requires
  them to agree (HLD-needs-driven-identity §5).
- **Disabled bindings** (`--disable`) stay keyed by provider and capability, so disabling an offer disables every
  consumer's contract of it.
- **Assembly storage** checks that the compiled contracts cover exactly the selected offers, at most once per offer
  and consumer.
- **Runtime bundle** file names already include each contract's id hash, so edge contracts get their own files.
- **Service bindings** (not hosted) name the contract's consumer in `consumer_instance` as well: a component edge's
  `instance_name` is the consuming component's claim slug, as for hosted bindings (§6), and a root contract's stays
  `flowfoundry-host`, the host owner's instance.

## 5. Pins in the child contract (DCP decision D1)  (implemented)

Each hosted component's child contracts carry, beside today's `artifactCoordinates`, `artifactSha256` and
`claimHash`, the frozen companion set from the catalog:

```yaml
metadata:
  extensions:
    companionArtifacts:               # sorted by coordinates; omitted for components without hosted_activation
      - { coordinates: com.fasterxml.jackson.core:jackson-annotations:2.17.2, sha256: "…" }
      - …
```

`compile` refuses `CATALOG_COMPANION_MISSING` if any companion is absent. `compile` also refuses
`COMPANION_SHADOWS_SHARED_API` if a companion jar contains classes under the placed host's shared prefixes: the host
would refuse it as `ARTIFACT_SHADOWS_SHARED_API`, so Fabric reports it at compile time. `verify --catalog` treats a
companion's hash drift like a component's.

## 6. Runtime bindings for hosted contracts (DCP decision D2)  (implemented)

For a child contract whose provider is hosted, `fabric runtime-bindings` writes a binding for an in-process provider:

- `deployment_kind: IN_PROCESS`, with no `base_url` and no `endpoint_ref`, because an in-process provider has no
  endpoint. The development `base_url` is never written for these.
- `consumer_instance` names the contract's consumer, with its claim slug as `instance_name`: the host for a root
  contract, the consuming component for a component edge (§4.1).
- `provider_instance.host` names the host's claim identity (the host entry's packaged claim, or the policy's external
  identity) for a component edge. A root contract's consumer is the host itself, so it carries no `host` and its
  binding keeps its bytes (DCP HLD-C2 C).
- `credentials_ref` keeps the conventional `secret://<tenant>/provider-access/<instance>`.
- `configuration` carries only the deployment layer of the component's configuration (below), never the packaged
  defaults, which the host reads from the pinned jar itself.

**Component configuration (DCP decision D2, resolved).** DCP defines it (HLD-C §3.10 and §6.1 rule 8; Java LLD,
*Component configuration*). A component ships `META-INF/unfurl-config.yaml` in its jar: a schema of its keys and
defaults for those it fixes. Kotak packages its API hosts, host allowlist, currency and resource limits there, and
leaves `accountRef` and `sessionRef` to each deployment. Fabric's part:

- **Scan** reads the file from the jar's base `META-INF/` path, as data, with DCP's `ComponentConfigurationSchema`,
  and keeps the schema on the catalog entry. An invalid file makes the entry not selectable, with the DCP diagnostic.
  `plan` lists each hosted component's deployment keys, so the operator knows what `runtime-bindings` will ask for.
- **`runtime-bindings`** takes deployment values per component, applied to all of that component's bindings:

  ```text
  --component-config <claimUri>#<key>=<value>            inline, written to configuration.values
  --component-config <claimUri>#<key>=config://<path>    a reference, written to configuration.config_refs
  --component-config <claimUri>#<key>=secret://<path>    for a secret-ref key, written to configuration.values
  ```

  Fabric validates them with DCP's own validator before writing anything. Every `source: deployment` key must be
  given, a fixed key can't be overridden, a `tighten` override can't widen, and a `secret-ref` must be `secret://`.
  Failures are collected and name the component, key and rule. Fabric never guesses a value. A `config://` reference is
  not resolved here, because its value lives in the deployment's store. The host resolves it and checks it again at
  admission.
- **Where overridden values live.** A value given inline belongs to a provisioned binding revision. `assembly-bind`
  can sign a repository index covering its payload hash; deployment provisioning must verify that index, hash and
  release/tenant/environment/revision before installing the binding bytes. Neither the host's binding codec nor its
  validator verifies that signature, and a read-only overlay does not authenticate its source (DCP LLD, *Binding trust
  boundary*). A value given as `config://` lives in the deployment's configuration store and is
  resolved by the host's `ConfigResolver`: for Foundry, files such as a mounted Kubernetes ConfigMap through
  `deployment-config-resolver`, or a contributed resolver for Vault, Azure App Configuration, the Kubernetes API or
  similar. Either way the jar's schema bounds what it can be.

**Implementation.**
- Scan refuses an entry whose packaged file is invalid, as `INVALID_COMPONENT_CONFIGURATION` with DCP's failures.
- `runtime-bindings` takes `--catalog`, required exactly when the contract hosts a component, and reads the packaged
  schemas there (`runtime/HostedComponentConfiguration`).
- Each inline `--component-config` value is converted to the key's declared type (`integer`, `boolean`,
  comma-separated `list<T>`). A value that does not convert stays a string, so DCP's validator refuses it. Nothing is
  coerced silently.
- `--component-config` is refused for a contract that hosts no component.
- Hosted bindings are `IN_PROCESS`, with no base URL and no endpoint reference. Their consumer instance is the host,
  with the host's claim slug as instance name.
- `plan` lists each hosted component's deployment keys from its packaged schema (§10).
- `RuntimeBindingSetGenerator` builds a DCP `RuntimeBindingSet` and writes it with DCP's `RuntimeBindingCodec`, so the
  document format and its set invariants (unique binding and contract ids) have one owner; Fabric's own mapper is gone.

## 7. Signed child contracts from the CLI  (implemented)

Studio's `dcpRuntimeBundle` (`claims/` plus one signed `contracts/frozen/*.frozen.json` per child contract, through
DCP `ContractFreezer`) moves to `compile.DcpRuntimeBundleWriter`. Studio and the CLI both call it.
`fabric sign --dcp-runtime-bundle <out.zip>` writes the bundle with the same key that signs the contract. This also
removes the guide's limit that only Studio can produce the bundle. The bundle includes the selected providers'
claims, so it needs `--catalog`, the catalog the contract was compiled from; every selection must be found there by
artifact SHA-256.

Runtime-bundle claim names are collision-safe. Identical canonical claims selected from several component artifacts
are included once. When distinct claims share a URI filename slug (including different versions of one URI), each
filename includes its full canonical claim hash; singleton slugs retain their established names. Consumers load claims
by their content/identity, not by assuming a URI slug is unique. Child contracts and the aggregate root remain unchanged.

The bundle also carries the signed aggregate root, `contracts/root.frozen.json`, frozen and signed the same way. Its
`contains` metadata pins the children, so a host verifies the set with DCP's `VerifiedComposition`: the children it
receives must be exactly the root's closure. That is what lets a host decide an optional component (for example
`identity-context`) from the signed composition: deleting a child's file fails the load instead of removing the
component. The root sits beside `contracts/frozen/`, not in it, so readers of the children are unchanged.

## 8. Emit: the admitted-component overlay  (implemented)

`emit` and `deploy` take `--catalog`. When the signed plan has hosted entries it is required and becomes the
`local-compose` target's `componentArtifactsPath`; for a plan without them it is refused, the emitter's own rule, before
any target runs. After an emit or a stitched deploy, every `HOSTED_COMPONENT_EXPORT` artifact prints
`operatorDelivery=<absolute path> host=<claimUri>@<claimVersion> (not mounted or started: deliver it to that host)`,
read from its `host.json`. Fabric's CLI tests use fake backends for these, so the overlay itself is tested in
`unfurl-deploy-emitter` (`AdmittedComponentOverlayRendererTest`).

`fabric emit` passes the catalog folder to the emitter as `componentArtifactsPath` when the plan has a hosted
component. The emitter (HLD-E §4.0b) writes, per hosting service, an overlay from the DCP runtime bundle, the runtime
bindings and the catalog:

```text
foundry-admitted/                    mounted read-only at /opt/unfurl/foundry/admitted
  components/*.jar                   claim-bearing jar and companions, copied and re-hashed against the pins
  contracts/frozen/*.frozen.json     only the hosted components' child contracts
  runtime-binding.yaml               only their bindings
  trust-keys/*.pem
```

Copying from the operator's local catalog keeps `emit` offline (HLD-E §13.4). The emitter downloads nothing.

How the overlay reaches its host depends on the host:

- **Mounted.** The host is a selected service this compose target renders (Foundry above).
- **Export-only.** The host is external (the policy's `external` identity), or a selected service this emit does not
  render locally (routed to the `remote` backend, such as a `REMOTE_MICROSERVICE`). The same layout goes to
  `hosted-exports/<host-slug>/` with a `host.json` naming the identity the host must have. It is listed in the emit
  manifest as `delivery: operator` and printed by `emit`/`deploy`, so delivering it is a visible operator step. The
  receiving host's DCP consumer check still applies.
- **Refused.** A rendered host the target cannot mount into (Kubernetes in this slice) fails with
  `HOSTED_COMPONENT_TARGET_UNSUPPORTED`. Kubernetes delivery is a separate design.

## 9. Delegating to DCP's shared rules  (done)

`CatalogManifestCodec.computeClaimHash` delegates to DCP `ClaimHash.canonical`, and
`CandidateValidator.isExternallyOwnedDependency` to DCP `Dependencies.isExternallyOwned` (which reads the qualifier
with `Dependencies.ownerOf`); Fabric's private canonical mapper and `ownerMarker` parser are deleted. Before the switch,
a one-off check hashed all 28 claims reachable to the build (Fabric's catalog fixtures and every packaged
`com.unfurl` claim) both ways and found them identical, so no existing pin changes; DCP's `ClaimHashTest` now pins the
canonical bytes with a golden value.

## 10. Plan, explain and diagnostics  (implemented)

Exact CLI forms: `plan` prints, under a candidate with hosted components, `hosted: <component> by <host>` (an external
host as `external <claimUri>@<claimVersion>`, `(named by policy)` when the policy chose it) or
`hosted: placement failed: <code>: <message>`, then `deployment keys: <claimUri> requires <key (type)>…; may change
<key (tighten|replace)>…`. After the candidates it prints `companions missing: <jar> <detail>` for each hosted jar the
scan left out. A candidate without hosted components prints exactly as before. `explain-deployment` prints `host=` and
`companionArtifacts=[coordinates@sha256…]` for every entry (`<none>` and `[]` when not hosted). `verify --catalog`
checks every companion a child contract pins against the catalog's companion index, in the same `hashDrifts` and
`missingFromCatalog` counts, and prints a `drift:` or `missing:` line per finding.

- `plan` prints `hosted: <component> by <host>` under each candidate, or the placement failure line, and
  `companions missing:` lines.
- `explain-deployment` prints `host=` and `companionArtifacts=` per entry.
- Studio's dependency audit shows the host edge and each companion with its hash: when the compiled candidate hosts
  components, the compile response carries the diagnostic artifact `hosted-components.json`, one
  `{ component, host, consumer: { claimUri, claimVersion }, companions: [{ coordinates, sha256 }] }` per hosted entry.

| Code | Step | Cause |
|---|---|---|
| `CATALOG_COMPANION_MISSING` | scan, plan, compile | A declared companion is not in the catalog. |
| `CATALOG_COMPANION_CONFLICT` | scan, plan, compile, Studio admission | Two jars share a companion's coordinates with different SHA-256; names every file and hash. |
| `COMPANION_SHADOWS_SHARED_API` | compile | A companion contains classes under the host's shared prefixes. |
| `HOST_PLACEMENT_MISSING` / `HOST_PLACEMENT_AMBIGUOUS` / `HOST_PLACEMENT_INVALID` | plan, compile | No, several, or a policy-named non-candidate host. |
| `CONFIG_*` (DCP codes) | scan, runtime-bindings | An invalid packaged `unfurl-config.yaml` (scan), or deployment values that break its schema: missing, unknown, fixed, widening, inline secret, given twice. |

## 11. Worked example: Foundry with the Kotak adapter  (run 11 November 2026 through emit and Foundry admission; guide: `docs/examples/foundry-assemblies`)

1. Catalog: the Foundry jar (with `component_host`), `kotak-neo-core` (with `hosted_activation`) and its six
   companions. `scan` prints `companions=6`.
2. `plan --needs needs/foundry-kotak-neo.yaml` → `EXACT`, Foundry and `kotak-neo-core`, `hosted: kotak-neo-core by
   unfurl-foundry` (inferred: Foundry is the only `ToolCapabilityRegistrar` host).
3. `compile` → the three Kotak child contracts have consumer `urn:unfurl:foundry@0.1.0` and six
   `companionArtifacts`; `sign --dcp-runtime-bundle` writes the bundle.
4. `runtime-bindings … --component-config unfurl://component/kotak-neo-adapter#accountRef=primary-equity
   --component-config unfurl://component/kotak-neo-adapter#sessionRef=secret://demo/kotak/primary-equity-session`
   → three `IN_PROCESS` bindings consumed by Foundry, each carrying those two values. The hosts, allowlist, currency
   and limits come from the jar. Adding `#maxRows=config://demo/kotak/max-rows` would let a ConfigMap tighten the row
   limit; `#portfolioBase=…` is refused as `CONFIG_KEY_FIXED`.
5. `emit` → the Foundry service plus `foundry-admitted/`. Foundry's profile binds `dcp-admitted-components` to
   `/opt/unfurl/foundry/admitted` (Foundry LLD), and DCP's host admits the three operations at startup.

## 12. Companion changes in other repos  (done)

| Repo | Change |
|---|---|
| unfurl-deployment | HLD-D §6.2a placement step; `DeploymentPolicy.componentHosts`; `BindingPlanEntry.host`. |
| unfurl-deploy-emitter | HLD-E §4.0b overlay emission from `componentArtifactsPath`, bundle and bindings. |
| unfurl-dcp | All in UnfurlSystemsLab/unfurl-dcp#20, including component configuration (D2) and the `ComponentConfigurationSchema` validator Fabric reuses. |
| unfurl-foundry | `component_host` block in Foundry's packaged manifest, matching its runtime `SharedApi`. |
| unfurl-adapter-kotak-neo | `hosted_activation` from its exporter; a packaged `META-INF/unfurl-config.yaml` (hosts, allowlist, currency and limits packaged; `accountRef` and `sessionRef` from the deployment); `KotakInvocableFactory` reading `ActivationContext.configuration()` instead of resolving an `adapterConfig` reference; the activation in `kotak-neo-foundry`. |

## 13. Tests

- **Scan:** companion indexing by `pom.properties`; a missing companion reported on the entry; two identical copies
  deduplicated with both paths listed; two different builds of one `-SNAPSHOT` reported as `CATALOG_COMPANION_CONFLICT`
  naming both files and hashes, with the dependent entry unselectable, and the same result for every file order; a
  shaded jar with several `pom.properties` never indexed.
- **Placement:** inferred, policy-named, external, none, ambiguous, invalid; byte stability of plans without hosted
  components.
- **Compile:** consumer party for hosted children and unchanged consumers for others; `companionArtifacts` sorted and
  hashed; refusal for a missing or shadowing companion. One contract per edge: a root-only offer compiles as before;
  an offer two components need gets one contract each, named by consumer and with distinct ids, plus a root contract
  when the needs ask for it, except when the root consumer is itself a dependent (one contract, its edge); `neededBy`
  is the same on all of them; a hosted provider whose consumer runs on another
  host, or as a service of its own, is refused `HOST_PLACEMENT_INVALID` naming the edge; a consumer placed on the
  provider's host, or that host itself, compiles.
- **Runtime bindings:** `IN_PROCESS` without endpoints; host instance name; a component edge of a hosted provider
  names its consumer in `consumer_instance` and the host in `provider_instance.host`, and a root contract has no
  `host`; a service binding's component edge names its consumer instance by claim slug; every identity contract gets the same identity values; Kotak's `accountRef` inline and
  `sessionRef` as `secret://` written to `values`, and `maxRows` as `config://` written to `config_refs`; a missing
  deployment key, a fixed-key override, a widening override and a plain-string secret each refused with every failure
  listed; no packaged default ever copied into a binding.
- **Scan:** a jar's packaged configuration schema read from the base path; an invalid one makes the entry unselectable.
- **CLI bundle:** byte-identical to Studio's for the same compiled contract and key.
- **Claim hash delegation:** identical hashes for every fixture.
- **Black box:** a Fabric-compiled Foundry + synthetic hosted component package that DCP's host admits (once
  UnfurlSystemsLab/unfurl-dcp#20 is implemented).
