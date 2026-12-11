rootProject.name = "aimon-sandbox"

include(
    // The workspace sandbox (docs/design/workspace-sandbox.md §4.1), filled by implementation step 3 (§18):
    // the identifier-based tools, `SandboxBackend` and the Docker/Kubernetes backends it replaces were deleted
    // rather than kept alongside it. The testkit joined with step 3, the OpenSandbox provider with step 4;
    // `aimon-sandbox-store-jdbc` (step 6) joins as its step lands.
    "aimon-sandbox",
    "aimon-sandbox-testkit",
    "aimon-sandbox-opensandbox",
    // Optional Spring Boot auto-configuration: `aimon.sandbox.*` properties onto the builders, and the wiring the
    // integration guide used to have every host copy (docs/guide/aimon-core-integration.md §2.3).
    "aimon-sandbox-spring-boot-starter",
)

project(":aimon-sandbox").projectDir = file("modules/aimon-sandbox")
project(":aimon-sandbox-testkit").projectDir = file("modules/aimon-sandbox-testkit")
project(":aimon-sandbox-opensandbox").projectDir = file("modules/aimon-sandbox-opensandbox")
project(":aimon-sandbox-spring-boot-starter").projectDir = file("modules/aimon-sandbox-spring-boot-starter")

// No BOM, and that is a decision rather than an omission.
//
// A BOM earns its place when an application repeats one version across many dependency lines. This
// repository publishes one coordinate today, and the modules §4.1 adds put `aimon-sandbox` on `api`, so
// the realistic dependency block stays one line.
//
// Add one the moment that stops being true: a module a consumer takes without the SPI.
