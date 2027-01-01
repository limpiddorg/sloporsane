package org.limpidd.sos.mobile

internal data class FlowJobTabKey(val flowId: String, val nodeId: String, val filter: String)
internal data class FlowJobTab(val key: FlowJobTabKey, val label: String, val runs: List<FlowRun>, val initial: Boolean = false)

internal fun FlowActivityIndex.jobTabs(node: FlowAgent?): List<FlowJobTab> {
    if (node == null || node.input) return emptyList()
    val all = byAgent[node.id].orEmpty().sortedByDescending { it.awaitingDecision || it.taskPaused || it.status == "running" }
    fun tab(filter: String, label: String, jobs: List<FlowRun>) = FlowJobTab(FlowJobTabKey(flow.id, node.id, filter), label, jobs,
        initial = node.crewmateCheck && filter == "all")
    return buildList {
        if (node.humanValidation) add(tab("awaiting", "Awaiting decision", all.filter { it.awaitingDecision }))
        else add(tab("running", "Running", all.filter { it.status == "running" }))
        if (node.crewmateCheck) {
            add(tab("success", "Success", all.filter { it.status == "success" }))
            add(tab("failure", "Failure", all.filter { it.status == "failure" }))
        } else for (output in node.outputs) {
            val label = node.outputLabel(output)
            if (node.switchNode) {
                add(tab("condition:${output.conditionId}", label, all.filter { run ->
                    run.status == "success" && run.results.any { it.id == output.conditionId && it.satisfied }
                }))
            } else add(tab(output.event, label, all.filter { it.status == output.event && !it.awaitingDecision }))
        }
        add(tab("all", "All", all))
    }
}

internal data class FlowJobSelection(
    val key: FlowJobTabKey? = null, val ids: Set<String>? = null, val confirming: Boolean = false,
) {
    fun active(tabs: List<FlowJobTab>) = tabs.find { it.key == key } ?: tabs.find { it.initial } ?: tabs.firstOrNull()

    // A delete reply can move the next job out of this tab before Compose redraws it.
    fun visibleRuns(state: FlowState): List<FlowRun> {
        val flow = state.flows.find { it.id == key?.flowId } ?: return emptyList()
        val index = FlowActivityIndex(state, flow)
        return index.jobTabs(index.agents[key?.nodeId]).find { it.key == key }?.runs.orEmpty()
    }

    fun forTab(tab: FlowJobTab?): FlowJobSelection {
        if (tab == null || tab.key != key) return FlowJobSelection(tab?.key)
        if (ids == null) return this
        val eligible = tab.runs.filter { it.canDelete }.mapTo(mutableSetOf()) { it.id }
        val visible = ids.intersect(eligible)
        return copy(ids = visible, confirming = confirming && visible.isNotEmpty())
    }
}
