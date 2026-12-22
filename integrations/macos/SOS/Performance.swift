import os

// Instruments needs scope and duration only, never workspace or conversation data.
let macPerformance = OSSignposter(subsystem: "org.limpidd.sos.mac", category: "Workspace")
