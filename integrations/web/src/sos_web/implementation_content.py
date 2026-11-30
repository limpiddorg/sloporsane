"""Native labels over the shared immutable implementation presentation rules."""

from sos_tui import presentation_state as rules


def menu_rows(state, expanded, archive):
    rows = []
    for step, substep, disabled in rules.inspection_rows(state, expanded, archive):
        plan, built = state['plan']['steps'][step], state['steps'][step]
        part = rules.selected_item(state, (step, substep))
        human = substep == len(built['substeps'])
        active = state['status'] == 'running' and step == state['work_step']
        skipped = substep >= 0 and not human and rules.skipped(part)
        kind = 'step' if substep < 0 else 'human' if human else 'substep'
        title = f'{step + 1}. {plan["title"]}' if substep < 0 else 'Human validation' if human else f'{substep + 1}. {plan["substeps"][substep]["title"]}'
        status = 'unnecessary' if skipped else 'validated' if part['reviewed'] else 'active' if active and substep < 0 else 'ready' if part['complete'] else 'pending'
        summary = rules.performance_summary(part) if not human else ''
        if active and substep < 0:
            done, total = rules.substep_progress(built['substeps'])
            index = state['work_substep']
            current = 'Preparing implementation' if built.get('preparing') else plan['substeps'][index]['title'] if index < len(plan['substeps']) else 'Validating step'
            summary = f'[{done}/{total}] {" ".join(current.split()[:2])}…'
        rows.append({'step': step + 1, 'substep': substep + 1 if substep >= 0 else None,
                     'disabled': disabled, 'kind': kind, 'title': title, 'status': status, 'summary': summary,
                     'expandable': kind == 'step' and built['whole']['complete']})
    return rows
