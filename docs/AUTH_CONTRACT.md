# Authentication & Authorization Contract (Keycloak / OIDC)

This document defines the shared OpenID Connect (OIDC) contract between the **H.Essers Mapping Platform** application services (Frontend, Mapping Proposal, Mapping Converter, Version Control) and the **Keycloak** identity provider managed in separate infrastructure user stories.

---

## 1. Realm & Client Configuration

| Setting | Value (Default / Contract) | Notes |
| :--- | :--- | :--- |
| **Realm** | `essers-mapping` | Single realm for the Mapping Platform |
| **Frontend Client ID** | `essers-frontend` | Public OIDC client (no client secret) |
| **OAuth2 Flow** | Authorization Code + **PKCE (`S256`)** | Standard Flow enabled; Implicit Flow & Direct Access Grants (ROPC) **disabled** |
| **Scopes** | `openid profile email` | Standard OIDC claims for display name, username, and email |
| **Valid Redirect URIs** | `http://localhost:5173/*`, `https://<env-host>/*` | Must include the SPA callback path (`/auth/callback`) |
| **Valid Post-Logout Redirect URIs** | `http://localhost:5173/*`, `https://<env-host>/*` | Used by `end_session_endpoint` on logout |
| **Web Origins** | `http://localhost:5173`, `https://<env-host>` | Required for browser token exchange and silent refresh |

---

## 2. Roles & JWT Claims

### Required Roles
Roles are read from Keycloak's standard realm roles claim (`realm_access.roles`):

| Realm Role | Description | Access |
| :--- | :--- | :--- |
| `analyst` | Mapping analyst (default authorized user) | Full access to protected Frontend routes and Preparation-zone APIs |
| *(none / other)* | Authenticated user without `analyst` role | Blocked from protected routes and APIs (`403 Forbidden`) |

### User Identity Claims (UI & Traceability)
* **Display name:** `name` (fallback: `preferred_username`, then `email`, then `sub`)
* **Role label in UI:** Mapped from `realm_access.roles` (e.g. `analyst` → localized Analyst role label)
* **Backend traceability (`createdBy`, `user_created`, `updated_by`):** Always derived server-side from the verified Bearer JWT (`name` / `preferred_username`), never trusted from client-supplied request fields.

---

## 3. Session & Token Lifetimes

| Setting | Recommended Default | Behavior |
| :--- | :--- | :--- |
| **Access Token Lifespan** | `10 minutes` (`600s`) | Short-lived Bearer JWT; automatically renewed by the Frontend before expiry while the Keycloak session is active |
| **SSO Session Idle** | `30 minutes` (`1800s`) | After inactivity past this window, silent refresh fails and the Frontend clears local auth state and prompts re-login |
| **SSO Session Max** | `8 hours` (`28800s`) | Hard upper bound before full re-authentication is required |
| **Refresh Token** | Rotation enabled / bound to SSO session | Used securely by the OIDC client to obtain fresh access tokens without user interaction |

> For automated and manual expiry testing, shorter test-realm values (e.g. 60s access token, 120s SSO idle) may be configured in the testing realm while keeping the same client/backend contract.

---

## 4. HTTP Status & Public Endpoint Contract

### Protected Endpoints
All business endpoints in **Mapping Proposal**, **Mapping Converter**, and **Version Control** require a valid `Authorization: Bearer <access_token>` header:
* **`401 Unauthorized`**: Missing `Authorization` header, malformed token, invalid signature, wrong issuer, or expired token.
* **`403 Forbidden`**: Valid JWT, but the user does not have the required role (`OIDC_REQUIRED_ROLE`, default `analyst`).

### Public Infrastructure Endpoints
Health and metrics probes remain unauthenticated for Kubernetes and Prometheus:
* Frontend Nginx: `/healthz`, `/config.json`
* Mapping Proposal & Mapping Converter (FastAPI): `/health`, `/metrics`
* Version Control (Spring Boot): `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`

---

## 5. Logout Behavior

Clicking **Logout** in the Frontend must:
1. Clear all local authentication state and browser storage (in-memory tokens / `sessionStorage`).
2. Redirect the browser to Keycloak's `end_session_endpoint` with `id_token_hint` and `post_logout_redirect_uri` so the **Keycloak SSO session is also terminated**.

---

## 6. Environment Variables & Build-Once-Promotion

### Backend Services (FastAPI & Spring Boot)
| Variable | Local Default | Description |
| :--- | :--- | :--- |
| `AUTH_ENABLED` | `true` | Enables JWT authentication/authorization on protected API routes |
| `OIDC_ISSUER_URI` | `http://localhost:8090/realms/essers-mapping` | Expected JWT `iss` claim (public realm URL) |
| `OIDC_JWKS_URI` | `http://localhost:8090/realms/essers-mapping/protocol/openid-connect/certs` | JWKS endpoint used to fetch public signing keys (may point to internal K8s service DNS while `OIDC_ISSUER_URI` keeps the public URL) |
| `OIDC_AUDIENCE` | `essers-frontend` | Expected client/audience (`aud` or `azp`) |
| `OIDC_REQUIRED_ROLE` | `analyst` | Realm role required to access protected endpoints (`403` if absent) |

### Frontend (React / Vite / Nginx)
To preserve **Build-Once-Promotion** across `testing`, `production`, and `datacenter` without rebuilding the Docker image per environment:
* In **Kubernetes**, Nginx serves a runtime `/config.json` mounted from a ConfigMap containing `oidcAuthority`, `oidcClientId`, and `oidcRequiredRole`.
* In **local development (Vite)**, the Frontend falls back to `VITE_OIDC_AUTHORITY`, `VITE_OIDC_CLIENT_ID`, and `VITE_OIDC_REQUIRED_ROLE`.

---

## 7. Test Personas (Acceptance Verification)

| Persona | Keycloak Setup | Expected Behavior |
| :--- | :--- | :--- |
| **Authorized Analyst** | Personal account with realm role `analyst` | Can log in, sees personal name & role in UI, accesses all protected pages and APIs (`200`), tokens renew silently, logout ends app & Keycloak session |
| **Unauthorized User** | Personal account **without** `analyst` role | Logs in at Keycloak, sees `403 Geen toegang` screen in UI (no redirect loop), receives `403` from protected APIs |
| **Unauthenticated User** | Not logged in / expired session | Redirected to Keycloak login on protected routes, receives `401` from protected APIs |

---

## 8. Local Development Auto-Provisioning

For local development, `Scripts/docker-compose.sftp.yml` starts Keycloak on port `8090` with `--import-realm` using `Scripts/keycloak/essers-mapping-realm.json` so no manual GUI configuration is required:
* Admin Console: `http://localhost:8090` (`admin` / `devpassword`)
* Pre-seeded `analyst` user: `jan.janssens` / `devpassword` (`Jan Janssens`)
* Pre-seeded non-analyst user (`403` testing): `bezoeker` / `devpassword` (`Bezoeker Test`)

---

## 9. Kubernetes Deployment (Testing & Production)

In Kubernetes, Keycloak and persistent PostgreSQL (Longhorn PVC) live in `Kubernetes/base/auth/` and are exposed over HTTPS at `/auth` through Envoy Gateway. See [Kubernetes/base/auth/README.md](../Kubernetes/base/auth/README.md) for required GitHub Secrets (`KEYCLOAK_DB_PASSWORD`, `KEYCLOAK_ADMIN_PASSWORD`), NetworkPolicies, environment URLs, and persistence verification steps.
