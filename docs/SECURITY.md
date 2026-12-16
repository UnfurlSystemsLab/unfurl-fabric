# Security Notes: Unfurl Fabric

`unfurl-fabric` handles design-time contract compilation and Studio API workflows. It should be treated as a control-plane component because it reads component claims, produces signed deployment handoff artifacts, and can expose draft composition state through Studio.

## Trust Boundaries

Target-bound Studio deployment is an infrastructure side-effect boundary. When tenant membership
is enforced, apply also requires a host-authorized user in `UNFURL_STUDIO_DEPLOYMENT_OPERATORS`
(or `unfurl.studio.deployment.operators`). The trusted-network local mode keeps its existing
unauthenticated behavior; do not expose it as an authenticated multi-tenant deployment service.
Adapters run with their execution host's permissions, not the browser's. Never grant Studio an
unrestricted Docker socket to make the availability probe pass. Private journals retain exact
contract/environment hashes; raw process streams and exception details are not returned to UI.
The optional dedicated worker uses mandatory bearer authentication on a private control network,
an operator tenant allowlist, UUID-derived confined workspace paths and digest-pinned dispatch.
HTTPS is required outside an explicitly trusted network. Platform profiles own worker endpoints
and credential files; environments select an ID only. Its Docker socket confers host-level Docker
authority, so this is a trusted platform executor rather than a tenant sandbox. Only the operation
subdirectory and transient secret handoffs are shared; signing keys and the encrypted secret store
remain unmounted. No application identity choice disables worker transport authentication.

- Component artifacts and catalog manifests are untrusted inputs until scanned, hashed, and classified.
- Operator needs, deployment policies, and trust policies are control-plane inputs.
- Studio HTTP clients are not trusted unless protected by the surrounding deployment environment.
- Authoring AI output is advisory until converted into validated catalog-backed intents and compiled.

## Studio Server Exposure

`StudioServer` is intended for local/dev Studio workflows by default.

- Default bind address is loopback: `127.0.0.1`.
- Binding to non-loopback addresses prints a warning.
- Built-in CORS only allows loopback HTTP origins.
- No production authentication provider is built into `StudioServer`.

If the Studio API is deployed beyond local development, put it behind an authenticated gateway and enable tenant checks:

```text
UNFURL_STUDIO_REQUIRE_TENANT_HEADER=true
```

Clients should send:

```text
X-Unfurl-Tenant
X-Unfurl-User
X-Unfurl-Tenant-Memberships
```

## Secrets

Deployment secret provisioning uses the existing tenant authorization boundary. The local SecretResolver adapter
keeps AES-GCM ciphertext and a separate owner-only master key in `studio-deployment-secrets/` beside Studio state.
Back up this complete directory securely: deleting the master key makes saved values unreadable. API responses carry
names and opaque edit revisions only; there is no plaintext read endpoint. UI password fields are cleared on submission
and never written to browser storage. Values do not enter snapshots, emit previews, contracts, diagnostics, exports or
command arguments. Local apply resolves only required names and deletes its owner-only temporary env file on exit.
Secret saves do not update a running service or rotate an existing credential store automatically. Reuse existing
encryption keys for existing installations. Access without identity remains restricted to the documented trusted
network; authenticated deployments require gateway-enforced tenant membership and encrypted transport.

Studio's tenant signing-key setup stores generated private material in owner-only `studio-signing/` storage beside
the state file. It is excluded from assembly snapshots, exports and HTTP responses. Back up this directory securely
with state; loss of it prevents further signing with that identity. The UI exposes public fingerprints and public-key
downloads only. Generation does not imply trust: the operator explicitly approves the displayed public fingerprint.
Tenant approval never edits operator-supplied signing keys or trust directories. Access uses the same trusted-network
or authenticated gateway tenant membership boundary as the rest of Studio; do not expose an unauthenticated Studio.

Secret stores (unfurl-deploy-emitter HLD-E3, accepted 2026-12-16): each deployment environment names its own store
and mode. Studio's store serves `local-compose` only; Kubernetes and cloud environments name a store of their own, so
no exported assembly depends on Studio and the worker never writes a Kubernetes `Secret` holding a value. External
stores are checked by metadata before apply, never read by Fabric. Runtime inputs still refuse any `secrets` folder.

Fabric must not embed secret values in generated substrate profiles or contract metadata.

`SubstrateProfileDeriver` excludes secret-like environment keys such as key, token, secret, password, API key, and access key names. Keep this behavior covered when adding new substrate metadata sources.

## Contract Integrity

- Catalog entries and claim hashes are content-pinned.
- Compiled contracts include the selected binding plan and substrate profile hash.
- Signed contracts are the deployment handoff artifact.
- Verification should check signatures, trust keys, and catalog drift before accepting a contract.

## Authoring AI

Authoring requests can delegate to Foundry over `UNFURL_FOUNDRY_DCP_ENDPOINT`.

Treat generated authoring proposals as untrusted suggestions. They must flow back through catalog-backed validation, intent application, candidate compilation, deployment resolution, and signing before deployment.

## Operational Guidance

- Do not expose `StudioServer` directly on a public network.
- Keep state and asset roots scoped per environment.
- Avoid placing credentials in catalog metadata, needs files, deployment policies, or layout state.
- Use signed contracts for deployment handoff, not raw Studio session state.
- Re-run verification after catalog updates or trust policy changes.

