# CoSky Dashboard

React 19 dashboard for CoSky microservice governance. The UI is built with shadcn/ui on Base UI and Tailwind CSS 4, with Monaco for configuration editing and React Flow for service topology.

## Development

Requires Node 22.12+ (or ^20.19.0) and pnpm 10 (`packageManager` in `package.json`).

```bash
pnpm install
pnpm dev
```

The page expects the API on its own origin: `pnpm dev` proxies `/v1` to a server on `:8080` (or `$COSKY_API_URL`), such as `cosky-server --dev`.
The API is resolved against the page's address and the assets are relative, so the same build works at `/` and under any path a reverse proxy serves it at (see the wiki's Dashboard guide, "Behind a reverse proxy").
Set `VITE_ENVIRONMENT_NAME` to show an explicit environment or cluster name in the authenticated header.

## Verification

```bash
pnpm lint
pnpm build
pnpm test:unit
pnpm test:ui
pnpm test:coverage
```

`test:ui` runs the Playwright end-to-end suite against an isolated mocked API (`tests/ui/mock-api.ts`). It covers signing in (token and OIDC), shell and path-prefix proxy behavior, Dashboard overview, configurations, services and instances, namespaces, service accounts, roles, role bindings, and paginated lists.

`test:coverage` generates HTML, JSON summary, and LCOV reports in `coverage/` and enforces 80% statements, functions, and lines plus 75% branches.

Run the real-backend suite against the Dashboard hosted by a CoSky server with auth enabled and a bootstrap or admin token:

```bash
COSKY_REAL_URL=http://localhost:8080 \
COSKY_REAL_TOKEN='<bootstrap or admin token>' \
pnpm test:ui:real
```

The real suite uses unique resource names, exercises mutations through the hosted UI, and removes the resources it creates.

## API Client Generation

Generate the OpenAPI document from the repository root first, then regenerate the TypeScript clients:

```bash
# from the repository root
./gradlew :api:generateOpenApi

# from dashboard/
pnpm generate
```
