package org.limpidd.sos.mobile

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal data class SwitchCondition(val id: String, val name: String = "", val criterion: String = "") {
    fun payload() = obj("id" to id, "name" to name, "criterion" to criterion)
}

internal data class SwitchResult(val id: String, val name: String, val satisfied: Boolean, val reason: String)
internal data class SwitchEvaluation(
    val id: String, val status: String, val output: String, val results: List<SwitchResult>, val message: String = "",
) {
    val statusLabel get() = flowStatusLabel(status, humanValidation = false, switchNode = true)
}
internal data class ConditionSource(val runId: String, val conditionId: String, val name: String)
internal data class FlowContextOutput(
    val agentName: String, val output: String, val status: String,
    val humanValidation: Boolean = false, val switchNode: Boolean = false,
    val sourceWorkspace: String? = null,
) {
    val statusLabel get() = flowStatusLabel(status, humanValidation, switchNode)
}
internal data class ValidationContext(val task: String, val previous: List<FlowContextOutput>, val latest: FlowContextOutput)

private fun flowStatusLabel(status: String, humanValidation: Boolean, switchNode: Boolean, awaitingDecision: Boolean = false) = when {
    switchNode && status == "success" -> "Evaluated"
    switchNode -> status.replaceFirstChar { it.uppercase() }
    !humanValidation -> status
    awaitingDecision -> "Awaiting decision"
    else -> verdictLabels(true)[status] ?: status.replaceFirstChar { it.uppercase() }
}

internal fun Record.withCondition(id: String) = if (id.isEmpty()) this else Record(this + obj("conditionId" to id))

internal data class FlowRule(
    val agentId: String = "", val event: String = "success", val count: Int = 1,
    val match: String = "", val required: Boolean = false, val conditionId: String = "",
) {
    fun payload() = obj("agentId" to agentId, "event" to event, "count" to count, "match" to match, "required" to required)
        .withCondition(conditionId)
}

internal data class ModelSelection(
    val provider: String, val model: String, val contextLimit: Long? = null, val reasoning: String? = null,
) {
    fun matches(row: Record) = provider == row.str("provider") && model == row.str("model")
    fun payload() = buildJsonObject {
        put("provider", provider)
        put("model", model)
        contextLimit?.let { put("contextLimit", it) }
        reasoning?.let { put("reasoning", it) }
    }
}

internal data class FlowAgent(
    val id: String = "", val name: String = "New agent", val icon: String = "bot", val color: String = "mist",
    val mode: String = "slop",
    val instructions: String = "", val criterion: String = "The task meets all requirements in my instructions.",
    val onSuccess: String = "Summarize the result and supporting evidence.",
    val onFailure: String = "Explain the blocker and what is needed next.",
    val notify: Boolean = false,
    val notifyRunning: Boolean = false, val notifySuccess: Boolean = false, val notifyFailure: Boolean = false,
    val inboxRunning: Boolean = false, val inboxSuccess: Boolean = false, val inboxFailure: Boolean = false,
    val policy: String = "all", val minimum: Int = 1, val rules: List<FlowRule> = emptyList(),
    val input: Boolean = false,
    val trigger: TriggerGroup? = null,
    val selection: ModelSelection? = null,
    val humanValidation: Boolean = false, val humanValidationEnabled: Boolean = true, val notifyArrival: Boolean = false,
    val switchNode: Boolean = false, val conditions: List<SwitchCondition> = emptyList(),
    val memoryMode: MemoryMode? = null,
    val crewmateCheck: Boolean = false,
) {
    val gate get() = humanValidation || crewmateCheck
    val ordinaryAgent get() = !input && !gate && !switchNode
    val canSetMemory get() = ordinaryAgent
    val outputs get() = when {
        input -> listOf(FlowOutput(id, "input"))
        crewmateCheck -> listOf(FlowOutput(id, "success"))
        switchNode -> conditions.map { FlowOutput(id, "condition", it.id) }
        else -> listOf(FlowOutput(id, "success"), FlowOutput(id, "failure"))
    }
    val verdictRules get() = rules.filterNot { it.event == "input" }
    fun payload() = obj("id" to id, "name" to name, "icon" to icon, "color" to color, "input" to input, "mode" to mode, "instructions" to instructions,
        "criterion" to criterion, "onSuccess" to onSuccess, "onFailure" to onFailure, "notify" to notify,
        "notifySuccess" to notifySuccess, "notifyFailure" to notifyFailure, "scope" to "flow", "policy" to policy,
        "minimum" to minimum, "rules" to rules.map { it.payload() }).let { fields ->
            buildJsonObject {
                fields.forEach { (key, value) -> put(key, value) }
                if (crewmateCheck) {
                    put("crewmateCheck", true)
                } else if (humanValidation) {
                    put("humanValidation", true)
                    put("humanValidationEnabled", humanValidationEnabled)
                    put("notifyArrival", notifyArrival)
                } else {
                    if (switchNode) {
                        put("switchNode", true)
                        put("conditions", JsonArray(conditions.map { it.payload() }))
                    } else if (!input) {
                        put("notifyRunning", notifyRunning)
                        put("inboxRunning", inboxRunning)
                        put("inboxSuccess", inboxSuccess)
                        put("inboxFailure", inboxFailure)
                        trigger?.let { put("trigger", it.payload()) }
                        memoryMode?.let { put("memoryMode", it.wire) }
                    }
                    if (!input) selection?.let { put("selection", it.payload()) }
                }
            }
        }
}

internal data class Flow(
    val id: String = "", val name: String = "", val stages: List<List<FlowAgent>> = emptyList(),
    val graph: Boolean = false, val version: Long? = null,
    // Keep write capabilities even if the last node of that type is removed.
    val switchSupport: Boolean = stages.any { stage -> stage.any { it.switchNode } },
    val canDelete: Boolean = false,
    val crewmateId: String = "",
    val crewmateCheckSupport: Boolean = stages.any { stage -> stage.any { it.crewmateCheck } },
) {
    fun payload(memorySupport: Boolean = false) = buildJsonObject {
        put("id", id)
        put("name", name)
        put("graph", graph)
        put("stages", JsonArray(stages.map { stage -> JsonArray(stage.map { it.payload() }) }))
        if (switchSupport) put("switchSupport", true)
        if (crewmateCheckSupport) put("crewmateCheckSupport", true)
        if (memorySupport) put("memorySupport", true)
    }
}

internal data class FlowRun(
    val id: String = "", val flowId: String = "", val taskId: String = "", val agentId: String = "",
    val agentName: String = "", val sessionId: String = "", val anchor: String = "", val parents: List<String> = emptyList(),
    val status: String = "", val output: String = "", val unread: Boolean = false, val canResume: Boolean = false,
    val canDelete: Boolean = false,
    val runNumber: Long? = null, val flowVersion: Long? = null,
    val manual: Boolean = false,
    val humanValidation: Boolean = false, val sourceName: String = "", val awaitingDecision: Boolean = false,
    val switchNode: Boolean = false, val results: List<SwitchResult> = emptyList(),
    val conditionSources: List<ConditionSource> = emptyList(),
    val validationContext: ValidationContext? = null,
    val previousContext: List<String>? = null,
    val humanValidationEnabled: Boolean = true,
    val decisionText: String = "",
    val canReevaluate: Boolean = false, val switchActivation: String = "", val switchMessage: String = "",
    val switchHistory: List<SwitchEvaluation> = emptyList(),
    val crewmateCheck: Boolean = false, val checkState: String = "", val diveId: String = "",
) {
    val switchEvaluation get() = SwitchEvaluation(switchActivation, status, output, results, switchMessage)
    val legacyValidation get() = humanValidation && humanValidationEnabled && validationContext == null
    val numberLabel get() = "#${runNumber ?: taskId}" + flowVersion?.let { " · Flow v$it" }.orEmpty() +
        if (manual) " · Manual" else ""
    val label get() = "$agentName $numberLabel"
    val taskPaused get() = crewmateCheck && status == "waiting"
    val statusLabel get() = when {
        taskPaused -> "Task paused"
        crewmateCheck && checkState == "continued" -> "Continued"
        crewmateCheck && checkState == "stopped" -> "Stopped"
        humanValidation && !humanValidationEnabled && status == "success" -> "Automatic success"
        else -> flowStatusLabel(status, humanValidation, switchNode, awaitingDecision)
    }
    val checkDetail get() = if (!taskPaused) "" else when (checkState) {
        "validation" -> "Waiting for your approval"
        "refused" -> "Refused"
        "accepted" -> "Accepted"
        "correction" -> "Correction in progress"
        "review" -> "Under review"
        else -> ""
    }
    val waitingForDecision get() = humanValidation && awaitingDecision && status == "waiting"
    val unreadResult get() = unread && (humanValidation || status == "running" || status == "success" || status == "failure" || status == "error")
    val clearable get() = unreadResult && !awaitingDecision
    // The original dive is a navigation target, never this job's own session.
    val conversationId get() = if (crewmateCheck) diveId else sessionId
    val canOpenOrRead get() = conversationId.isNotBlank() || unreadResult
}

internal data class FlowTask(
    val id: String = "", val flowId: String = "", val request: String = "", val status: String = "",
    val inputId: String = "", val taskNumber: Long? = null, val inputName: String = "",
) {
    val statusLabel get() = if (status == "no runs") "No jobs" else status.replaceFirstChar { it.uppercase() }
}

internal data class FlowQueue(
    val flowId: String = "", val agentId: String = "", val sourceId: String = "", val runIds: List<String> = emptyList(),
)

internal data class JobAge(val amount: Int, val unit: String) {
    val valid get() = amount in 1..9999 && (unit == "days" || unit == "months")
    val label get() = "$amount ${if (amount == 1) unit.removeSuffix("s") else unit}"
}

internal data class FlowRetention(val age: JobAge, val automatic: Boolean) {
    val label get() = if (automatic) "On · ${age.label}" else "Off"
}

internal data class FlowState(
    val flows: List<Flow> = emptyList(), val tasks: List<FlowTask> = emptyList(),
    val runs: List<FlowRun> = emptyList(), val queues: List<FlowQueue> = emptyList(),
    val batches: List<FlowBatch> = emptyList(),
    val contextOutputs: Map<String, FlowContextOutput> = emptyMap(),
    val retention: FlowRetention? = null,
    val retentionError: String = "",
    val defaultMemoryMode: MemoryMode? = null,
) {
    val inbox by lazy {
        val entries = runs.asReversed().filter { it.clearable || it.waitingForDecision }.groupBy { it.flowId }
        flows.mapNotNull { flow -> entries[flow.id]?.let { flow to it } }
    }
    val clearableNotifications by lazy {
        inbox.flatMap { (_, jobs) -> jobs.filter { it.clearable } }
    }
}

private fun Record.flowMemoryMode(key: String): MemoryMode? {
    if (key !in this) return null
    return requireNotNull(MemoryMode.entries.find { it.wire == str(key) }) { "Invalid flow memory mode." }
}

private fun Record.flowAgent() = FlowAgent(
    str("id"), str("name"), str("icon"), str("color"),
    str("mode").also { require(it == "slop" || it == "sane") { "Invalid flow agent mode." } },
    str("instructions"), str("criterion"), str("onSuccess"), str("onFailure"),
    notify = flag("notify"), notifyRunning = flag("notifyRunning"), notifySuccess = flag("notifySuccess"), notifyFailure = flag("notifyFailure"),
    inboxRunning = flag("inboxRunning"),
    inboxSuccess = flag(if ("inboxSuccess" in this) "inboxSuccess" else "notifySuccess"),
    inboxFailure = flag(if ("inboxFailure" in this) "inboxFailure" else "notifyFailure"),
    policy = str("policy"), minimum = int("minimum") ?: 1,
    rules = items("rules").map { FlowRule(it.str("agentId"), it.str("event"), it.int("count") ?: 1, it.str("match"), it.flag("required"),
        it.str("conditionId")) },
    input = flag("input"),
    trigger = get("trigger")?.jsonObject?.triggerGroup(),
    selection = get("selection")?.jsonObject?.let {
        ModelSelection(it.str("provider"), it.str("model"), it.long("contextLimit"), it.str("reasoning").ifBlank { null })
    },
    humanValidation = this["humanValidation"] == JsonPrimitive(true),
    humanValidationEnabled = this["humanValidationEnabled"] != JsonPrimitive(false), notifyArrival = flag("notifyArrival"),
    switchNode = this["switchNode"] == JsonPrimitive(true),
    conditions = items("conditions").map { SwitchCondition(it.str("id"), it.str("name"), it.str("criterion")) },
    memoryMode = flowMemoryMode("memoryMode"),
    crewmateCheck = this["crewmateCheck"] == JsonPrimitive(true),
)

private fun Record.positiveFlowNumber(key: String) =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }

private fun Record.contextOutput() = FlowContextOutput(str("agentName"), str("output"), str("status"),
    flag("humanValidation"), flag("switchNode"), if ("sourceWorkspace" in this) str("sourceWorkspace") else null)

private fun Record.validationContext(): ValidationContext? {
    if (this["humanValidation"] != JsonPrimitive(true)) return null
    val context = obj("validationContext")
    val outputs = context.items("outputs").map { it.contextOutput() }
    val latest = outputs.lastOrNull() ?: return null
    return ValidationContext(context.str("task"), outputs.dropLast(1), latest)
}

private fun Record.switchResults() = items("results").map { result ->
    val satisfied = result["satisfied"]
    require(satisfied == JsonPrimitive(true) || satisfied == JsonPrimitive(false)) { "Invalid Switch result." }
    SwitchResult(result.str("id"), result.str("name"), result.flag("satisfied"), result.str("reason"))
}

internal fun Record.flowState(received: TimeMark = TimeSource.Monotonic.markNow()): FlowState {
    fun rows(key: String, label: String = key) = requireNotNull(get(key) as? JsonArray) { "Missing flow $label." }.map { it.jsonObject }
    return FlowState(
        flows = rows("flows").map { flow ->
            val stages = flow.getValue("stages").jsonArray.map { stage -> stage.jsonArray.map { it.jsonObject.flowAgent() } }
            Flow(flow.str("id"), flow.str("name"), stages, flow.flag("graph"), flow.positiveFlowNumber("version"),
                canDelete = flow["canDelete"] == JsonPrimitive(true), crewmateId = flow.crewmateId())
        },
        tasks = rows("tasks").map { FlowTask(it.str("id"), it.str("flowId"), it.str("request"), it.str("status"),
            it.str("inputId"), it.positiveFlowNumber("taskNumber"), it.str("inputName")) },
        runs = rows("runs", "jobs").map { FlowRun(it.str("id"), it.str("flowId"), it.str("taskId"), it.str("agentId"), it.str("agentName"),
            it.str("sessionId"), it.str("anchor"), it.words("parents"), it.str("status"), it.str("output"), it.flag("unread"),
            it["canResume"] == JsonPrimitive(true), it.flag("canDelete"), it.long("runNumber")?.takeIf { number -> number > 0 },
            it.positiveFlowNumber("flowVersion"), it.flag("manual"), it["humanValidation"] == JsonPrimitive(true),
            it.str("sourceName"), it["awaitingDecision"] == JsonPrimitive(true), it["switchNode"] == JsonPrimitive(true),
            it.switchResults(), it.items("conditionSources").map { source ->
                ConditionSource(source.str("runId"), source.str("conditionId"), source.str("name"))
            }, it.validationContext(), if ("previousContext" in it) it.words("previousContext") else null,
            humanValidationEnabled = it["humanValidationEnabled"] != JsonPrimitive(false),
            crewmateCheck = it["crewmateCheck"] == JsonPrimitive(true), checkState = it.str("checkState"), diveId = it.str("diveId"),
            decisionText = it.str("decisionText"), canReevaluate = it["canReevaluate"] == JsonPrimitive(true),
            switchActivation = (it["switchActivation"] as? JsonPrimitive)?.takeIf { id -> id.isString }?.content.orEmpty(),
            switchMessage = it.str("switchMessage"), switchHistory = it.items("switchHistory").map { previous ->
                SwitchEvaluation(previous.str("id"), previous.str("status"), previous.str("output"),
                    previous.switchResults(), previous.str("message"))
            }) },
        queues = rows("queues").map { FlowQueue(it.str("flowId"), it.str("agentId"), it.str("sourceId"), it.words("runIds")) },
        batches = if ("batches" !in this) emptyList() else rows("batches").map {
            FlowBatch(it.str("flowId"), it.str("agentId"), it.str("agentName"), requireNotNull(it.long("version")),
                it.str("provider"), it.str("taskId"), it.words("runIds"), it.obj("trigger").triggerGroup(received),
                it.str("hint"), it.flag("canTrigger"))
        },
        contextOutputs = obj("contextOutputs").mapValues { it.value.jsonObject.contextOutput() },
        retention = get("retention")?.jsonObject?.let {
            val age = JobAge(it.int("amount") ?: 0, it.str("unit"))
            require(age.valid && it["amount"] == JsonPrimitive(age.amount) && it["automatic"] == JsonPrimitive(it.flag("automatic"))) {
                "Invalid job retention policy."
            }
            FlowRetention(age, it.flag("automatic"))
        },
        retentionError = str("retentionError"),
        defaultMemoryMode = flowMemoryMode("defaultMemoryMode"),
    )
}
