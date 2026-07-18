rootProject.name = "traya"

include(
    "libs:telemetry-model",
    "libs:schema",
    "libs:common-security",
    "services:telemetry-gateway",
    "services:stream-processor",
    "services:intelligence",
    "services:intelligence:app",
    "services:intelligence:detection",
    "services:intelligence:dependency",
    "services:intelligence:correlation",
    "services:intelligence:rca",
    "services:intelligence:timeline",
    "services:api-bff",
)
