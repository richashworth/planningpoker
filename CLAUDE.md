# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```bash
# Full build (frontend + backend + tests)
cd planningpoker-web && npm ci && npm run build && cd ..
./gradlew planningpoker-web:jar planningpoker-api:build

# Backend only (build + tests) — requires frontend JAR
./gradlew planningpoker-api:build

# Run backend tests only
./gradlew planningpoker-api:test

# Run a single test class
./gradlew planningpoker-api:test --tests "com.richashworth.planningpoker.controller.GameControllerTest"

# Run Playwright e2e tests (requires backend running on port 9000)
cd planningpoker-web && npx playwright test

# Build the deployable native binary (GraalVM)
cd planningpoker-web && npm run build && cd ..
./gradlew planningpoker-web:jar
GRAALVM_HOME=$HOME/.sdkman/candidates/java/25.0.2-graalce \
  ./gradlew planningpoker-api:nativeCompile

# Smoke-test the binary end-to-end
./scripts/smoke-test-native.sh
```

**Important:** `planningpoker-web:jar` must run before `planningpoker-api:compileJava` / `:nativeCompile` (not combined). The API depends on the web JAR via a `files()` reference, and combining them in a single invocation causes a configuration-time race.

## Running Locally

**Backend** (port 9000): `./gradlew planningpoker-api:bootRun`

**Frontend dev server** (port 3000, proxies API to 9000):
```bash
cd planningpoker-web && npm install && npm run dev
```

**Single-service JVM mode** (fast iteration; native compile is slower):
```bash
cd planningpoker-web && npm run build && cd ..
./gradlew planningpoker-web:jar
./gradlew planningpoker-api:bootJar
java -jar planningpoker-api/build/libs/planningpoker-api-*.jar
```

**Single-service native mode** (matches production binary; ~80 s to compile):
```bash
GRAALVM_HOME=$HOME/.sdkman/candidates/java/25.0.2-graalce \
  ./gradlew planningpoker-web:jar planningpoker-api:nativeCompile
./planningpoker-api/build/native/nativeCompile/planningpoker
```

## Architecture

Two-module Gradle project: `planningpoker-web` (React 19 frontend) and `planningpoker-api` (Spring Boot 4.2 backend). In production, the frontend is packaged as a JAR containing static files under `META-INF/resources/`, which the API includes as a dependency. GraalVM native-image compiles the whole thing — backend code + embedded frontend resources — into a single self-contained binary served from a Linux container.

### Frontend Stack

- **React 19** with functional components and hooks
- **MUI v9** with custom dark/light theme (toggle in header)
- **Redux 5** + `@reduxjs/toolkit` 2.x + react-redux 9 (`useSelector`/`useDispatch`)
- **react-router-dom v7** (`Routes`, `useNavigate`; imported from `react-router-dom`)
- **chart.js 4** + react-chartjs-2 v5 for results bar chart
- **@stomp/stompjs** via custom `useStomp` hook for WebSocket
- **Vite 8** for build/dev server
- Code-split: vendor chunks (react, mui, charts, redux) + lazy-loaded route pages

### Frontend -> Backend Communication

- **REST** (via axios): `POST /createSession`, `/joinSession`, `/vote`, `/reset`, `/logout`; `GET /sessionUsers`, `/refresh`, `/version`
- **WebSocket** (STOMP over SockJS at `/stomp`): real-time updates pushed to `/topic/results/{sessionId}` and `/topic/users/{sessionId}`

### Backend

- **Spring Boot 4.2** with Java 25
- **State management:** All session state is in-memory (synchronized Guava `ListMultimap`). Session IDs are 12-char URL-safe Base64 tokens (9 random bytes from `SecureRandom`). A scheduled task (`ClearSessionsTask`) periodically clears all sessions.
- **SPA routing:** `SpaWebConfig` forwards unknown routes to `index.html` so client-side routing works on page refresh.
- **State sync:** After a mutation, `MessagingUtils.sendResultsMessage()` / `sendUsersMessage()` publishes a single typed `Message` envelope to the relevant `/topic/...`. Clients reconcile via a monotonic `round` (epoch) counter: a newer round replaces state, an equal round unions results, older rounds are ignored — so duplicate or out-of-order broadcasts are idempotent.

## Web JAR Packaging Chain

1. `npm run build` outputs to `planningpoker-web/build/`
2. `planningpoker-web:jar` packages `build/` into JAR under `META-INF/resources/`
3. `planningpoker-api` depends on `planningpoker-web:jar` via `implementation files('../planningpoker-web/dist/libs/planningpoker-web.jar')`
4. `planningpoker-api:compileJava` has explicit `dependsOn ':planningpoker-web:jar'`

**Note:** The web module's `buildDir` is set to `dist` (not `build`), so the JAR output goes to `planningpoker-web/dist/libs/planningpoker-web.jar`. The `build/` directory is the Vite output, not Gradle's build directory.

## Validation Rules

- Usernames: 2-20 chars, alphanumeric + spaces/hyphens/underscores only
- Vote values: server-side whitelist derived from the session's `SchemeConfig` via `SessionManager.getSessionLegalValues`
- Session membership required for voting, resetting, and logging out
- No authentication — users are identified by name within a session

## Testing

- **Backend unit tests:** JUnit 5 + Mockito, run with `./gradlew planningpoker-api:test`. `nativeTest` (running unit tests as a native binary) is **not** wired up — JUnit Platform's launcher conflicts with native-image build-time initialization. Production binary is validated via Playwright e2e instead.
- **E2E tests:** Playwright (chromium), 48 tests across `planning-poker.spec.js`, `session-labels-csv.spec.js`, and `epoch-flicker.spec.js`. Run with `cd planningpoker-web && npx playwright test` (Playwright config spins up backend + dev server automatically)
- **CI:** GitHub Actions runs six jobs on every push to master and every PR: `lint` (ESLint + Prettier check + `spotlessCheck`) → `build-web` → `unit-tests` + `e2e-tests` + `native-image` (parallel) → `release` (semantic-release on master only). Test jobs require `build-web` to pass; `native-image` only requires `lint`. The `native-image` job builds the production `Dockerfile` and smoke-tests the running container against `/version`, `/createSession`, `/sessionUsers`, and `/stomp/info`.

## Deployment

Deployed to Railway via a multi-stage `Dockerfile` that builds a GraalVM native-image binary from source on every master push. Stages: Node builds the React frontend → GraalVM CE 25 compiles the Spring Boot backend to a native ELF binary → a distroless `base-debian12:nonroot` image runs it (only `libz.so.1` is copied in from a debian-slim helper stage). No JVM or shell in the runtime stage. Reflection hints for the WebSocket broadcast types live in `NativeRuntimeHints.java` and are wired via `@ImportRuntimeHints` on the application class — Spring's AOT processor handles the rest automatically. Railway config in `railway.toml`; `startCommand = "/app/planningpoker"` is pinned. App reads `$PORT` env var (defaults to 9000). Health check at `/actuator/health`.

**Cold start:** native binary boots in <100 ms; user-perceived first request after Railway wakes a sleeping Free-tier container is ~1.7 s (down from ~30 s on the JVM build).

**Automated releases:** semantic-release runs after every green master push. Conventional commit prefixes drive version bumps: `fix:` → patch, `feat:` → minor, `BREAKING CHANGE` footer → major. `chore:`/`docs:`/`test:` commits produce no release. semantic-release publishes a `v{version}` tag and a GitHub release with auto-generated notes — **no JAR or binary is uploaded**, since Railway rebuilds from source. Config in `.releaserc.json`.

**Version stamping:** `/version` reads from the JAR manifest. The Docker build context excludes `.git`, so the deployed app reports the short SHA of the commit Railway built (`RAILWAY_GIT_COMMIT_SHA`), or `dev` if none is passed. Local Gradle builds use `git describe` (see `gitTagVersion()` in `planningpoker-api/build.gradle`); `gradle.properties` holds only a placeholder.

Live at: https://planning-poker.up.railway.app

## Project

**Planning Poker**

A real-time planning poker web app for distributed teams. Hosts pick an estimation scheme (Fibonacci, T-shirt, Simple, or Custom) when creating a game, and all participants see the matching cards for that session.

### Constraints

- **Tech stack**: Spring Boot 4.2 + Java 25 backend, React 19 + MUI v9 + Redux 5 + RTK frontend — no new frameworks
- **In-memory state**: No database — all session state lives in `SessionManager` and is ephemeral
- **No authentication**: users are identified by name within a session; the 12-char session ID is the only access control

## Technology Stack

## Languages
- JavaScript (ES modules) - Frontend source (`planningpoker-web/src/**/*.js`, `*.jsx`)
- Java 25 - Backend source (`planningpoker-api/src/main/java/**/*.java`)
- HTML - SPA entry point (`planningpoker-web/index.html`)
## Runtime
- Node.js 22 (CI test jobs, dev server); Node 26 in the Docker frontend build stage and the CI `release` job (semantic-release 26 needs >=26.13)
- JDK 25 via Eclipse Temurin (CI + local dev toolchain) and **GraalVM CE 25** (Docker build stage for `nativeCompile`; install locally via `sdk install java 25.0.2-graalce`)
- Runtime container has no JVM — the native binary is the only executable
- npm (frontend) - `planningpoker-web/package-lock.json` present (lockfile committed)
- Gradle 9.9 (backend/build orchestration) - wrapper at `gradlew`
## Frameworks
- React 19.3 - Frontend UI framework (`planningpoker-web/src/`)
- Spring Boot 4.2.0 - Backend application framework (`planningpoker-api/`)
- MUI v9 (`@mui/material` ^9.0.0) - Component library with custom theme
- `@emotion/react` ^11.11.0 and `@emotion/styled` ^11.11.0 - CSS-in-JS (required by MUI)
- Redux 5.0.1 + `@reduxjs/toolkit` 2.15 - Global state store wired via `configureStore` in `planningpoker-web/src/App.jsx`
- react-redux 9.3 - React bindings (`useSelector`/`useDispatch`)
- Async actions are plain thunks (RTK's default middleware includes `redux-thunk`); no extra promise middleware
- react-router-dom 7.18 - Client-side routing (`planningpoker-web/src/App.jsx`)
- chart.js 4.6 + react-chartjs-2 5.2 - Results bar chart (`planningpoker-web/src/containers/ResultsChart.jsx`)
- `@stomp/stompjs` 7.5 - STOMP over WebSocket client
- sockjs-client 1.6.1 - SockJS transport fallback
- Both consumed via custom `useStomp` hook at `planningpoker-web/src/hooks/useStomp.js`
- axios 1.21 - REST API calls (`planningpoker-web/src/actions/index.js`)
- Vitest 5.0 - Frontend unit test runner (config in `planningpoker-web/vite.config.js`)
- `@playwright/test` 1.65 - E2E tests (config at `planningpoker-web/playwright.config.js`)
- JUnit 6.1 (`junit-bom:6.1.3`) - Backend unit tests
- Mockito 5.25 - Backend mocking
- Vite 8.4 + `@vitejs/plugin-react` 6.3 - Frontend build and dev server (`planningpoker-web/vite.config.js`)
- Gradle 9.9 - Backend build and packaging (`build.gradle`, `planningpoker-api/build.gradle`)
- JaCoCo - Backend code coverage reporting (configured in `planningpoker-api/build.gradle`)
- Spring Boot DevTools - Live reload in development
## Key Dependencies
- `com.google.guava:guava:33.8.0-jre` - Synchronized `ListMultimap` used for all session/user/estimate storage in `planningpoker-api/src/main/java/com/richashworth/planningpoker/service/SessionManager.java`
- `org.springframework.boot:spring-boot-starter-websocket` - STOMP WebSocket broker
- `org.springframework.boot:spring-boot-starter-actuator` - Health check endpoint at `/actuator/health`
- `lodash` 4.17.21 - Frontend utility functions
- `spring-boot-starter-web` - Spring MVC REST controllers
- `spring-messaging` - STOMP message broker integration
## Configuration
- Backend port configured via `$PORT` env var (defaults to 9000); set in `planningpoker-api/src/main/resources/application.properties`
- CORS allowed origins configurable via `app.cors.allowed-origins` property (defaults to `*`)
- No `.env` files present; Railway injects `$PORT` at runtime
- `planningpoker-web/vite.config.js` - Vite build config: outDir `build/`, manual chunk splitting (vendor/mui/redux/charts), dev proxy rules to backend port 9000
- `planningpoker-web/build.gradle` - Packages `build/` into JAR under `META-INF/resources/`
- `planningpoker-api/build.gradle` - Spring Boot module + GraalVM Native Build Tools plugin; depends on web JAR via `files('../planningpoker-web/dist/libs/planningpoker-web.jar')`
- `build.gradle` (root) - Sets Gradle 9.9 wrapper, Java 25 release target for all projects
- `planningpoker-api/src/main/resources/application.properties` - WebSocket message size limits, actuator exposure, logging levels
## Platform Requirements
- Node.js 22+
- JDK 25 (Eclipse Temurin for everyday dev; **GraalVM CE 25** required for `nativeCompile`)
- Backend on port 9000; frontend dev server on port 3000 (proxies API calls to 9000)
- Deployed as a GraalVM native binary: `planningpoker-api/build/native/nativeCompile/planningpoker`
- Docker: multi-stage `Dockerfile` (Node frontend → GraalVM CE 25 native compile → distroless runtime); built from source on every Railway redeploy
- Health check: `GET /actuator/health`

## Conventions

## Naming Patterns
- React components: PascalCase `.jsx` (e.g., `PlayGame.jsx`, `GamePane.jsx`, `NameInput.jsx`)
- Hooks: camelCase prefixed with `use`, `.js` extension (e.g., `useStomp.js`)
- Redux reducers: `reducer_<domain>.js` snake_case (e.g., `reducer_game.js`, `reducer_results.js`)
- Redux action index: `actions/index.js` (single barrel file)
- Config: `Constants.js` PascalCase
- Theme: `theme.js` lowercase
- Java classes: PascalCase matching Spring conventions (e.g., `GameController`, `SessionManager`, `MessagingUtils`)
- Java test classes: `<ClassName>Test` suffix (e.g., `GameControllerTest`)
- Java packages: lowercase, domain-structured (`com.richashworth.planningpoker.controller`)
- Frontend: camelCase for handlers prefixed by verb (e.g., `handleSubmit`, `handleLogout`, `handleCopy`, `handleThemeToggle`)
- Action creators: camelCase verbs (e.g., `createGame`, `joinGame`, `leaveGame`, `resultsUpdated`)
- Java methods: camelCase verbs (e.g., `createSession`, `registerUser`, `isSessionActive`, `validateUserName`)
- Java test methods: `test<MethodName>` prefix (e.g., `testJoinSession`, `testCreateSession`)
- Frontend: camelCase throughout
- Redux action type constants: `UPPER_SNAKE_CASE` strings (e.g., `'create-game'`, but constant names are `CREATE_GAME`)
- Java: camelCase for locals/fields; `UPPER_SNAKE_CASE` for static constants (e.g., `MAX_USERNAME_LENGTH`, `USERNAME_PATTERN`)
- No TypeScript — project is plain JavaScript (.jsx/.js) for frontend
- Java uses standard class/interface naming
## Code Style
- ESLint 9 (flat config) at `planningpoker-web/eslint.config.mjs` — eslint:recommended + plugin:react/{recommended,jsx-runtime} + plugin:react-hooks/recommended + prettier (last, to disable conflicting stylistic rules)
- Prettier configured in `planningpoker-web/.prettierrc`
- `eslint-disable-next-line` comments used inline where needed (e.g., `// eslint-disable-next-line no-underscore-dangle` in `src/App.jsx`)
- Java style follows standard IntelliJ/Google conventions; `.idea/codeStyles` directory present
- Frontend: 2 spaces (observed throughout all .jsx/.js files)
- Java: 4 spaces
- Frontend: single quotes for imports and strings; template literals for interpolation
- JSX attributes use double quotes
- Frontend: omitted (no semicolons at end of statements in .jsx files)
## Import Organization
- None — all imports use relative paths (`../`, `./`)
- Project classes first, then third-party (Guava, SLF4J), then JDK classes
## React Component Patterns
- Global state: Redux (`useSelector`/`useDispatch`) for session, game state, results, users, voted flag
- Local state: `useState` for UI-only state (form inputs, menu anchor, copied flag, selected card)
- Layout via `Box` with `sx` prop — inline style system, not CSS files or `makeStyles`
- No separate style files; all styles in `sx` prop or `theme.js`
- Component variants: `variant="contained"` for primary, `variant="outlined"` for secondary buttons
- Theme customization centralized in `src/theme.js` — shared config object spread into dark/light variants
## Redux Patterns
- Store wired via `configureStore` from `@reduxjs/toolkit` (RTK includes `redux-thunk` by default)
- Event actions: `{ type, payload?, meta? }` plain object creators (e.g., `gameCreated()`, `userRegistered()`)
- Async actions: thunks — `(args) => async (dispatch) => { try { dispatch(...success) } catch { dispatch(...error: true) } }`. No `createAsyncThunk` yet; the existing `error: true` flag pattern is the convention
## Error Handling
- Frontend: action creators `.catch()` errors and dispatch `showError(msg)` (`err.response?.data?.error || 'Fallback message'`); non-critical failures use `console.error`; no global error boundary
- Backend: `ErrorHandler` (`@ControllerAdvice`) maps `IllegalArgumentException` → 400, `HostActionException` → 403, all others → 500; controllers let exceptions propagate
## Logging
- SLF4J + Logback on the backend; `logger.info` for business events, `logger.error` for unexpected failures; user- and session-identifying values hashed via `LogSafeIds.hash(...)` before logging
## Comments
- Inline explanatory comments for non-obvious logic (e.g. `// Fallback: if we voted but no WS results arrive within 8s...`)
- `eslint-disable` inline comments when rule suppression is required

## Architecture

## Pattern Overview
- React SPA communicates with Spring Boot API via REST (mutations) and STOMP/WebSocket (real-time state updates)
- All backend state is held in-memory (no database); sessions are ephemeral
- In production, the frontend is embedded inside the GraalVM native binary and served as static files
## Layers
- Purpose: Top-level page components, one per route
- Location: `planningpoker-web/src/pages/`
- Contains: `Welcome.jsx`, `CreateGame.jsx`, `JoinGame.jsx`, `PlayGame.jsx`
- Depends on: containers, Redux store, actions, `useStomp` hook
- Used by: React Router in `planningpoker-web/src/App.jsx`
- Purpose: Redux-connected components that read state and dispatch actions
- Location: `planningpoker-web/src/containers/`
- Contains: `Header.jsx`, `SessionHeader.jsx`, `GamePane.jsx`, `Vote.jsx`, `Results.jsx`, `ResultsChart.jsx`, `ResultsTable.jsx`, `UsersTable.jsx`, `SpectatorsTable.jsx`, `SessionHistory.jsx`
- Depends on: Redux store (`useSelector`, `useDispatch`), actions
- Used by: Pages
- Purpose: Presentational components with no Redux coupling
- Location: `planningpoker-web/src/components/`
- Contains: `Footer.jsx`, `Logo.jsx`, `NameInput.jsx`, `SchemeTile.jsx`, `ConsensusCardRail.jsx`, `LiveAnnouncer.jsx`
- Depends on: Props only
- Used by: Containers
- Purpose: Client-side application state
- Location: `planningpoker-web/src/reducers/`
- Contains: `reducer_game.js` (session/player identity), `reducer_results.js` (vote results), `reducer_users.js` (session participant list), `reducer_spectators.js`, `reducer_vote.js` (voted flag), `reducer_rounds.js` (completed-round history), `reducer_consensus.js` (host consensus override), `reducer_notification.js`
- Depends on: action constants from `planningpoker-web/src/actions/index.js`
- Used by: All containers via `useSelector`
- Purpose: Redux action creators; REST calls are initiated here using axios
- Location: `planningpoker-web/src/actions/index.js`
- Contains: `createGame`, `joinGame`, `leaveGame`, `vote`, `resetSession`, `kickUser`, `promoteUser`, `setLabel`, `setConsensusOverride`, `refresh`; plus event creators `usersUpdated`, `resultsReplace`, `resultsUnion`, `labelUpdated`, `userLeftReceived`, `kicked`, `roundCompleted`, `roundsReplace`, `consensusOverrideUpdated`, `consensusOverrideLocal`
- Depends on: axios, `API_ROOT_URL` from `planningpoker-web/src/config/Constants.js`
- Used by: Containers and pages that dispatch actions
- Purpose: REST endpoint handlers; validate input, delegate to service, trigger WebSocket push
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/controller/`
- Contains: `GameController.java` (session lifecycle + user/host management: create, join, logout, kick, promote, reset, setLabel, setConsensus, refresh), `VoteController.java` (vote submission), `AppController.java` (version endpoint), `ErrorHandler.java` (global exception handling), `HostActionException.java` (403 for host-only actions)
- Depends on: `SessionManager`, `MessagingUtils`
- Used by: Spring MVC dispatcher
- Purpose: Single stateful service holding all in-memory session data
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/service/SessionManager.java`
- Contains: Thread-safe maps for active sessions, session-to-users, session-to-estimates, last-activity timestamps
- Depends on: Guava `ListMultimap`, Java `ConcurrentHashMap`
- Used by: All controllers, `MessagingUtils`, `ClearSessionsTask`
- Purpose: Push updated state to all subscribers after mutations
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/util/MessagingUtils.java`
- Contains: `sendResultsMessage()`, `sendUsersMessage()`, `sendResetMessage()`, `sendUserLeftMessage()`, `sendRoundCompletedMessage()`, `sendConsensusMessage()` — each wraps the payload in a typed `Message` envelope (`RESULTS_MESSAGE` / `USERS_MESSAGE` / `RESET_MESSAGE` / `USER_LEFT_MESSAGE` / `ROUND_COMPLETED_MESSAGE` / `CONSENSUS_OVERRIDE_MESSAGE`) and publishes once to `/topic/results/{id}`, `/topic/users/{id}`, or `/topic/consensus/{id}`
- Depends on: `SimpMessagingTemplate`, `SessionManager`
- Used by: All controllers after state mutations
- Purpose: Spring configuration classes
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/config/`
- Contains: `WebSocketConfig.java` (STOMP endpoint at `/stomp`, topic prefix `/topic`), `SpaWebConfig.java` (SPA fallback to `index.html`), `CorsConfig.java` (configurable allowed origins)
- Purpose: Background maintenance of session state
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/tasks/ClearSessionsTask.java`
- Contains: Weekly full clear (`0 0 0 * * Sun`), 5-minute idle eviction (sessions inactive > 24h)
- Depends on: `SessionManager`
## Key Abstractions
- Purpose: Single source of truth for all server-side session state
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/service/SessionManager.java`
- Pattern: Singleton Spring component with synchronized data structures; no persistence layer
- Purpose: Idempotent state sync via round/epoch counter
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/util/MessagingUtils.java` + `planningpoker-web/src/reducers/reducer_results.js`
- Pattern: Each results payload carries a monotonic `round`. Clients use `resultsReplace` when the incoming round is newer, `resultsUnion` (merge by `userName`) when it matches, and ignore older rounds — so duplicate or out-of-order broadcasts are harmless.
- Purpose: Manages STOMP/SockJS lifecycle (connect, subscribe, reconnect, disconnect)
- Location: `planningpoker-web/src/hooks/useStomp.js`
- Pattern: Custom React hook; returns `{ connected }` boolean for UI feedback; auto-reconnects every 3s
- Purpose: Theme toggle shared between `App.jsx` and `Header.jsx`
- Location: `planningpoker-web/src/App.jsx` (exported as `useColorMode()`)
- Pattern: React Context with localStorage persistence under key `pp-theme`
## Entry Points
- Location: `planningpoker-web/src/index.jsx`
- Triggers: Browser loads `index.html`; Vite injects `index.jsx` as module entry
- Responsibilities: Mounts `<App />` into `#root` DOM element
- Location: `planningpoker-api/src/main/java/com/richashworth/planningpoker/PlanningPokerApplication.java` (Spring Boot main)
- Triggers: native binary process startup
- Responsibilities: Bootstraps Spring context, starts embedded Tomcat on `$PORT` (default 9000)
- `/` → `Welcome.jsx` (landing page with host/join CTAs)
- `/host` → `CreateGame.jsx` (username input, creates session)
- `/join` → `JoinGame.jsx` (username + session ID input, joins session)
- `/game` → `PlayGame.jsx` (voting and results view; redirects to `/` if not registered)
## Error Handling
- Backend: `@ControllerAdvice` in `planningpoker-api/src/main/java/com/richashworth/planningpoker/controller/ErrorHandler.java` handles `IllegalArgumentException` → 400, `HostActionException` → 403, all others → 500
- Frontend: axios `.catch()` in action creators; optimistic updates in `reducer_results.js` guard against `action.error`
- WebSocket: `useStomp` sets `connected: false` on disconnect, triggering a "Reconnecting..." banner in `GamePane.jsx`
- Fallback: If WebSocket results don't arrive within 8s after a vote, `PlayGame.jsx` calls `GET /refresh` to trigger a re-broadcast
## Cross-Cutting Concerns
