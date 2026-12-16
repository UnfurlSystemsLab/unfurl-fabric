# HLD: Exporting authored configuration with an assembly

| | |
|---|---|
| Status | Design, decisions taken by the product owner on 2026-12-16 (section 2) |
| Owner | unfurl-fabric (Studio export); effects on unfurl-dcp, unfurl-deployment, unfurl-deploy-emitter, unfurl-foundry and unfurl-ui (section 12) |
| Builds on | DCP HLD-C2 (claims, `api_documents`), unfurl-deployment `LLD-deployment-lifecycle` (D-SEQ runtime inputs, D-FT worker calls), emitter HLD-E §4.0d (composition parts), emitter HLD-E3 (secret delivery) |

## 1. Problem

An assembly is composed and compiled in Studio, deployed, and then configured through its components' own UIs. For
example, an operator opens Foundry's Configurator in a deployment and creates agents and compositions. That
configuration lives only in the deployment's stores, such as Foundry's `created-agents` and `created-compositions`
folders in its state volume.

When the assembly is exported, for example to run on Kubernetes where Studio is not part of the exported assembly
(HLD-E3 principle 8), the export carries the contract, its runtime bundle and the deployment files, but none of that
configuration. The exported assembly starts empty, and the operator must recreate every agent by hand.

Configuration reaches a component in four layers. Only the last is missing from an export:

| Layer | Where it lives | Who sets it | Travels with an export today |
|---|---|---|---|
| Packaged | `META-INF/unfurl-config.yaml` in the component's artifact (DCP LLD, *Component configuration*) | the component's author | Yes: the artifact is pinned by the contract |
| Deployment values | the runtime binding's `configuration.values` and `config://` references | the deployment environment | With the environment, not the assembly (out of scope, section 11) |
| Runtime profile | the component's deployment root, such as Foundry's profiles (Foundry `HLD-runtime-configuration-from-composition`) | the operator, as a runtime input | Yes, as a runtime input |
| **Authored** | the component's own stores | the component's own UI or API, while it runs | **No** |

This design calls the last layer **authored configuration**: what a component's own UI or API created while it runs,
held in its own stores. It is not a claim (claims change only by compile), not a deployment value, and not a secret.

## 2. Decisions (product owner, 2026-12-16)

1. **Scope: authored configuration only.** Deployment environments are not exported with it.
2. **Source: the component's own API.** The component remains the owner. A component that declares the capability
   (section 4) serves its authored configuration, and a component that does not is listed as not exportable, never
   skipped silently.
3. **Apply: seeded at first start.** The configuration is delivered to the component as files, pinned by hash, and the
   component loads it into its stores when they hold no authored configuration. It needs nothing at the target, such as
   Studio or a post-deploy step.
4. **Signing: pinned beside the contract.** A signed manifest pins every file's SHA-256 and the contract the
   configuration was read beside. The compiled contract itself does not change, because authored configuration changes
   at runtime without a recompile.

## 3. Principles

1. **The claim decides.** Only a component whose claim declares `authored_configuration` (DCP HLD-C2 A.16) is read or
   seeded. Nothing else, such as an environment variable, a profile or the reachability of a route, switches it on.
2. **The component owns its configuration.** Fabric never reads a component's stores or volumes. It asks the component,
   through the worker, and stores what the component answers.
3. **No secret values, ever.** Authored configuration holds references (`secret://`) only. A component never exports a
   value, Fabric refuses a file under a folder named `secrets` (any letter case), as for every runtime input, and secret
   values keep their own path (HLD-E3).
4. **Determinism.** The same configuration exports to the same bytes (section 5.3), so equal configurations have equal
   hashes and a seed can be recognised as already applied.
5. **All or nothing.** An export either holds every declaring component of the deployment or is not stored. A seed is
   either applied completely, resumed after an interruption, or not applied; it is never left half applied without
   the component saying so.
6. **Live configuration wins.** A seed never overwrites or deletes configuration a component already holds. When it is
   not applied for that reason, the component reports it (section 9.3).
7. **Both identity paths.** With identity in the contract, every call is authenticated and authorized. Without it,
   calls are unauthenticated on the trusted network, with the startup warning that already applies (section 10).

## 4. Declaring authored configuration (DCP HLD-C2 A.16)

A component's claim declares that it can export and seed authored configuration:

```yaml
authored_configuration:          # A.16, optional
  format: foundry-authored@1     # required: the component's format name and major version; opaque to Fabric
  export_path: /management/configuration   # required: a GET operation of the component's own api_documents (A.13)
```

- `export_path` must be a `GET` operation in one of the component's `api_documents`, with `x-dcp-access: protected`:
  authored configuration is never public. Which permission the route requires is the component's own authorization
  (Foundry: `foundry.configuration.export`), as for every protected product route.
- Declaring it is a promise of both halves: the component serves the export envelope (section 5.1) on that route, and
  at start it seeds from the files in its composition part (section 9).
- It belongs to the component that serves the route. In an aggregate, that is the claim whose `api_documents` hold
  the route; a parent never declares it for a child (A.13's rule).
- It is part of the claim and its canonical hash, so it changes only with a new artifact, like every claim field.

## 5. Formats

### 5.1 The export envelope (served by the component)

`GET <export_path>` returns `200` with `application/json`:

```json
{
  "format": "foundry-authored@1",
  "tenant": "acme",
  "files": [
    { "path": "agents/support-triage@1.json", "sha256": "<64 lower-case hex>", "content_base64": "<base64>" },
    { "path": "compositions/escalation@2.json", "sha256": "<hex>", "content_base64": "<base64>" }
  ]
}
```

The paths are illustrative; Foundry names its files by the base64url of `id@version` (Foundry management LLD).

Rules, checked by Fabric when it receives the envelope:
- `format` equals the claim's `authored_configuration.format`.
- `tenant` equals the tenant the request was made for (section 7.2).
- `files` is sorted by `path` in code-unit order, with no duplicates. It may be empty: nothing is authored.
- A `path` is relative and made of `/`-separated segments matching `[A-Za-z0-9._@-]+`, none of them `.` or `..`, and
  no segment named `secrets` in any letter case. At most 32 segments and 512 characters.
- Each file's `sha256` is the SHA-256 of its decoded bytes.
- At most 5000 files. The response is at most 16 MiB, the bound of a runtime input archive.
- The meaning of each file belongs to the component. Fabric never parses a file's content.

### 5.2 The configuration export (written by Fabric)

Fabric turns the envelopes of one deployment into a **configuration export**: a ZIP with this layout.

```
manifest.json                              # the signed manifest (5.4)
components/c1/agents/support-triage@1.json # the files of the first component, by its envelope path
components/c1/compositions/escalation@2.json
components/c2/...
```

`c<n>` numbers the components in the manifest's order, from 1.

### 5.3 Canonical forms

- **Manifest bytes.** DCP's canonical JSON, the form frozen contracts are signed over: UTF-8, object keys sorted by
  code unit, no insignificant whitespace, `snake_case` names, and integers without a fraction or exponent.
- **ZIP bytes.** Entries in code-unit order of their names, every timestamp `1980-01-01T00:00:00`, no extra fields, no
  comments, DEFLATE at level 9, and no directory entries. The same manifest and files therefore give the same archive,
  and the same runtime-input reference.
- **Component bundle digest.** The SHA-256 of the canonical bytes of the component's manifest entry. It identifies a
  component's configuration independently of where it was read from, and it is what a seed records (section 9.2).

### 5.4 The manifest

```json
{
  "manifest": {
    "manifest_version": 1,
    "contract_hash": "<hex>",
    "tenant": "acme",
    "source": { "deployment_id": "<uuid>", "environment": "local", "environment_hash": "<hex>" },
    "components": [
      {
        "folder": "c1",
        "claim_uri": "urn:unfurl:foundry",
        "claim_version": "0.1.0",
        "format": "foundry-authored@1",
        "files": [ { "path": "agents/support-triage@1.json", "sha256": "<hex>", "size": 1832 } ]
      }
    ],
    "not_exportable": [ { "claim_uri": "urn:unfurl:flow", "claim_version": "0.1.0", "reason": "NOT_DECLARED" } ]
  },
  "signature": { "algorithm": "<the contract signer's>", "signer_key_id": "<id>", "signature_base64": "<base64>" }
}
```

- `contract_hash` is the canonical hash of the compiled contract the source deployment runs (the signer's form,
  LLD-fabric-studio-api *Compile records*).
- `components` is ordered by `claim_uri`, then `claim_version`. `not_exportable` lists, in the same order, every
  component of the deployment whose claim does not declare A.16, so the operator sees what was not carried.
- `signature` is the `SignedContract` (DCP `trust`) of the manifest's canonical bytes, made by the signer that signed the
  contract. It is absent exactly when the contract was compiled unsigned, and a component then accepts the manifest
  under the same rule under which it accepts its unsigned composition.

## 6. Where an export is made, kept and used

```mermaid
sequenceDiagram
  participant Op as Operator (Studio)
  participant Fabric
  participant Worker as Deployment worker
  participant Comp as Component (deployment A)
  participant Inputs as Tenant runtime inputs
  participant Emit as Emitter
  participant Target as Component (deployment B)
  Op->>Fabric: Export authored configuration of deployment A
  Fabric->>Worker: CONFIGURATION_EXPORT (pinned to A)
  Worker->>Comp: GET export_path (tenant, identity)
  Comp-->>Worker: envelope
  Worker-->>Fabric: envelopes (bounded)
  Fabric->>Fabric: validate, build manifest, sign, write ZIP
  Fabric->>Inputs: store ZIP -> sha256 reference
  Op->>Fabric: bind runtimeInput.configurationPath = reference (environment B)
  Fabric->>Emit: emit with configurationPath
  Emit->>Target: composition part with configuration/
  Target->>Target: verify, seed at start
```

## 7. Reading: the `CONFIGURATION_EXPORT` operation (unfurl-deployment D-CX)

### 7.1 Source and pinning

- An export is made from one deployment: a current, successful `APPLY` of an environment, as for functional tests
  (D-FT). Any other source is refused with `CONFIGURATION_EXPORT_SOURCE_INVALID`.
- The request pins the deployment ID, its contract and environment hashes and an operation UUID. The operation shares
  the environment's serialization with deployment operations and tests.
- Fabric computes the component list from the deployment's retained signed contract and the claims of its runtime
  bundle: every component whose claim declares A.16 is read, and every other one is listed as `NOT_DECLARED`.

### 7.2 The call

- The worker makes the call, never Fabric or the browser, through D-FT's transport: the platform maps the tenant,
  environment and service to an exact origin, and no URL comes from a request.
- One `GET <origin><export_path>` per declaring component, carrying the deployment's tenant as every deployment call
  does. No redirects and no retries. 60 seconds per component and 300 seconds in all. A response over 16 MiB is cut off
  and refused.
- **Identity in the contract:** the worker sends its bound token, as D-FT does, and the component authorizes the
  route with its own permission for that tenant. `401` or `403` refuses the export with
  `CONFIGURATION_EXPORT_UNAUTHORIZED`, naming the component and the route.
- **No identity in the contract:** the call is unauthenticated on the trusted network, and the operation records that
  identity was absent.
- Concrete observation adapters fingerprint the deployment's workloads before and after, as D-FT does. A change refuses
  the export with `CONFIGURATION_EXPORT_DRIFT`.

### 7.3 Results

| Code | When |
|---|---|
| `CONFIGURATION_EXPORTED` | every declaring component answered a valid envelope; the export is stored |
| `CONFIGURATION_EXPORT_SOURCE_INVALID` | the source is not a current successful APPLY |
| `CONFIGURATION_EXPORT_SERVICE_UNMAPPED` | the worker maps no origin for the component's service in this tenant and environment (the D-FT service mapping); names the service |
| `CONFIGURATION_EXPORT_UNREACHABLE` | a component did not answer, timed out or answered other than `200` |
| `CONFIGURATION_EXPORT_UNAUTHORIZED` | `401` or `403` with identity in the contract |
| `CONFIGURATION_EXPORT_INVALID` | an envelope broke a rule of 5.1; the detail names the rule and the path, never content |
| `CONFIGURATION_EXPORT_TOO_LARGE` | a response over 16 MiB, or over 5000 files |
| `CONFIGURATION_EXPORT_DRIFT` | the deployment changed during the operation |

- Any failure fails the whole operation and stores nothing (principle 5). The result names every failing component.
- A read changes nothing, so lost contact with the worker fails the operation rather than leaving it UNKNOWN; it can
  be started again.
- Response bodies are never journaled, logged or returned raw. A valid envelope's files are stored only as the export,
  and only after validation.
- An export with no declaring component is still stored: its manifest lists everything as `not_exportable`, which is
  the honest answer.

## 8. Keeping and binding an export

- **Storage.** The ZIP is stored through the tenant's `DeploymentRuntimeInputs` port, the immutable, content-addressed
  store of runtime inputs (D-SEQ), and the operation returns its `sha256:` reference. Fabric also keeps a record per
  export in the tenant's Studio state (reference, manifest SHA-256, contract hash, source, components, time), so
  Studio can list them. A record never changes and is never imported from an assembly snapshot.
- **Binding.** An environment binds the export as `runtimeInput.configurationPath = sha256:<hex>`. `configurationPath`
  becomes an operator path option (`EmitTargetInputs.isOperatorPathOption`). It is materialized at emit like every
  runtime input, and on Compose it is packaged into the plan. Unlike the operator mounts it is a composition-part
  input, so `EmitTargetInputs` threads it on `k8s` as well.
- **Downloading.** Studio's export downloads offer the configuration export next to the contract artifacts, and the
  command line accepts it as `fabric emit --configuration <zip>` (section 11).
- **Checks at environment save and emit.** The manifest must parse and its files must match their hashes
  (`CONFIGURATION_INVALID`). Its `contract_hash` must equal the contract being emitted
  (`CONFIGURATION_CONTRACT_MISMATCH`, naming both hashes: the operator exports again from a deployment of the new
  contract). Every component it lists must be in the emitted plan and rendered with a composition part
  (`CONFIGURATION_COMPONENT_NOT_DEPLOYED`, or `CONFIGURATION_TARGET_UNSUPPORTED` when the target cannot deliver that
  component's part, section 9.4).

## 9. Delivering and seeding

### 9.1 Delivery (emitter HLD-E §4.0d)

- The composition part of each listed component also includes, under `configuration/`, the manifest and that
  component's files: `configuration/manifest.json` and `configuration/components/c<n>/...`. A component receives only
  its own files, but the whole signed manifest, which it needs to check the signature.
- Compose writes the part as a read-only folder. Kubernetes writes it as the projected ConfigMaps of the part, with the
  existing per-file limit (`COMPOSITION_PART_FILE_TOO_LARGE`).
- Foundry's own part (`FoundryCompositionRenderer`, Compose) includes it in the same way.

### 9.2 Seeding (the component, at start)

A component that finds `configuration/manifest.json` in its composition part, after verifying its composition:
1. Verifies the manifest's signature under the rule it applies to its contracts. Refuses to start with
   `CONFIGURATION_UNVERIFIED` otherwise.
2. Checks that `contract_hash` equals the hash of the root contract it verified. Refuses with
   `CONFIGURATION_CONTRACT_MISMATCH` otherwise.
3. Finds its own entry by `claim_uri` and `claim_version`. Without one, it seeds nothing.
4. Checks every file of its entry against its SHA-256. Refuses with `CONFIGURATION_UNVERIFIED` otherwise.
5. Decides from its seed record, which it keeps in the same stores, under the entry's bundle digest (5.3):

| Seed record | Authored configuration in the stores | Action | Reported state |
|---|---|---|---|
| none | none | validate every item, then record `IN_PROGRESS`, create every item, record `APPLIED` | `APPLIED` |
| `IN_PROGRESS`, same digest | any | resume: create every item again (creation is idempotent), record `APPLIED` | `APPLIED` |
| `IN_PROGRESS`, other digest | any | refuse to start, `CONFIGURATION_SEED_INCOMPLETE`, naming both digests | (not started) |
| `APPLIED`, same digest | any | nothing | `ALREADY_APPLIED` |
| `APPLIED`, other digest | any | nothing: live configuration wins | `NOT_APPLIED_STORE_NOT_EMPTY` |
| none | some | nothing: live configuration wins | `NOT_APPLIED_STORE_NOT_EMPTY` |

- Validation comes first and is complete: if any item is invalid, the component refuses to start with
  `CONFIGURATION_SEED_INVALID`, naming every invalid item and its rule. It never starts with part of the configuration
  it was shipped.
- A component whose stores are not bound, and whose entry has files, refuses to start with
  `CONFIGURATION_STORE_UNBOUND`. An entry without files is a no-op.
- The items are created for the manifest's `tenant`.
- What counts as authored configuration in the stores is the component's to define, and includes anything that would
  make an item impossible to create again, such as Foundry's tombstones of deleted agents.

### 9.3 Reporting

The component reports the seed in its readiness report and in a startup log line, with the state, the bundle digest
and, for `NOT_APPLIED_STORE_NOT_EMPTY`, the digest recorded earlier. `NOT_APPLIED_STORE_NOT_EMPTY` is a degraded
check: visible, and it does not hold readiness, because the live configuration is valid and authoritative. Studio
shows the state with the deployment's observations.

### 9.4 Targets

| Target | Delivery |
|---|---|
| `local-compose` | supported: the part's read-only folder |
| `k8s`, generic declared parts | supported: the part's ConfigMaps |
| `k8s`, Foundry | **not yet.** Foundry's composition part is Compose-only (HLD-E §4.0d: a Kubernetes Foundry runs from its image's defaults). Emit refuses with `CONFIGURATION_TARGET_UNSUPPORTED`, naming Foundry, until the separate design that delivers Foundry's deployment root and part on Kubernetes lands. It is never emitted without the configuration. |

## 10. Identity, both paths

| | Identity in the contract | No identity in the contract |
|---|---|---|
| Export call | authenticated with the worker's bound token; the component authorizes the protected route with its own permission for the tenant | unauthenticated on the trusted network; the operation records the absence |
| Studio routes | operator authorization, as deployment | the same routes, unauthenticated, as today |
| Seeding | local to the component, no call; the manifest's signature is checked as the contract's | the same |

## 11. Command line, and what is out of scope

- **Command line.** `fabric emit --configuration <zip>` passes an export to the emitter as `configurationPath`, with the
  checks of section 8. Studio and the command line share the manifest builder and the checks, and Studio never invokes
  the command line.
- **Out of scope:**
  - deployment environments and their deployment values (decision 1);
  - secret values (principle 3);
  - merging an export into a component that already has authored configuration, or keeping two deployments in sync:
    a seed applies only to empty stores (principle 6);
  - moving configuration to another tenant: an export seeds the tenant it was read from.

## 12. Effects on other repositories

| Repository | Change |
|---|---|
| unfurl-dcp | HLD-C2 A.16 `authored_configuration` and its validation rules (H); the claim model, parser and validator |
| unfurl-deployment | LLD-deployment-lifecycle D-CX: the `CONFIGURATION_EXPORT` operation over D-FT's transport |
| unfurl-deploy-emitter | HLD-E §4.0d: `configurationPath`, the part's `configuration/` folder and the emit checks |
| unfurl-foundry | the claim's A.16 declaration, `GET /management/configuration` and the seed at start (management LLD) |
| unfurl-ui | Studio: the export action on a deployment, the export list, binding an export to an environment, and the seed state |

## 13. Slices

1. **Export and seed on Compose.** DCP A.16; the D-CX operation; Fabric's validation, manifest, signing, storage and
   routes; Foundry's export route and seed; the emitter's Compose delivery; Studio's export action, list, environment
   binding and seed state. Exit: an agent created in one Compose deployment's Configurator is present after a second
   environment deploys the same contract with the export bound, in both identity paths, and a seed over existing
   configuration reports `NOT_APPLIED_STORE_NOT_EMPTY`.
2. **Kubernetes.** After the design that delivers Foundry's deployment root and part on Kubernetes: the same exit on a
   Kubernetes environment.
