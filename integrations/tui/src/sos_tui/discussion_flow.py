"""One-off Discussion flows: a turn-local graph over read-only job histories."""

from graphlib import TopologicalSorter
from time import monotonic

from rich.style import Style
from rich.text import Text
from textual.binding import Binding
from textual.containers import ScrollableContainer, Vertical
from textual.geometry import Region
from textual.widgets import Static

from .config import BACKGROUND_COLOR, BOLD_MD, MISC_MD, MUTED_COLOR, SANE_COLOR, SLOP_COLOR
from .turn_activity import ActivityToggle, format_duration


STATES = {
    'waiting': ('○', MUTED_COLOR), 'running': ('●', MISC_MD), 'blocked': ('!', BOLD_MD),
    'success': ('✓', SANE_COLOR), 'error': ('×', SLOP_COLOR), 'cancelled': ('–', MUTED_COLOR),
}


def caller_flows(summary, caller=None):
    result = []
    for flow in summary.get('flows', []):
        # Older summaries only identified the caller on started jobs.
        owner = flow.get('parentId') or next((node['job']['parentId'] for node in flow['nodes']
                                             if node.get('job') and node['job'].get('parentId')), None)
        if owner == caller and flow['nodes']:
            result.append(dict(flow, turn=summary['turn']))
    return result


def graph_lines(nodes):
    """Each vertical lane carries an edge until its destination row."""
    dependencies = {node['id']: node['dependsOn'] for node in nodes}
    children = {key: [] for key in dependencies}
    for key, parents in dependencies.items():
        for parent in parents:
            children[parent].append(key)
    lanes = []

    def allocate(key, start=0):
        if None not in lanes[start:]:
            lanes.append(None)
        index = lanes.index(None, start)
        lanes[index] = key
        return index

    def wires():
        return ' '.join('│' if key else ' ' for key in lanes)

    def junction(edges, split):
        line = list(wires())
        first, last = edges[0] * 2, edges[-1] * 2
        line[first], line[last] = '├', '┐' if split else '┘'
        for i in range(first + 1, last):
            if i % 2 == 0 and i // 2 in edges:
                line[i] = '┬' if split else '┴'
            else:
                line[i] = '┼' if line[i] == '│' else '─'
        return ''.join(line)

    for key in TopologicalSorter(dependencies).static_order():
        incoming = [i for i, target in enumerate(lanes) if target == key]
        lane = incoming[0] if incoming else allocate(key)
        if len(incoming) > 1:
            yield None, junction(incoming, False)
            for i in incoming[1:]:
                lanes[i] = None
        line = list(wires())
        line[lane * 2] = '*'
        yield key, ''.join(line)
        targets = children[key]
        lanes[lane] = targets[0] if targets else None
        if len(targets) > 1:
            edges = [lane] + [allocate(child, lane + 1) for child in targets[1:]]
            yield None, junction(edges, True)
        elif targets:
            yield None, wires()


class FlowToggle(ActivityToggle):
    def render(self):
        flow = self.parent.summary
        spinner = f' {self.spinner}' if flow['running'] else ''
        duration = flow['duration_ms']
        if flow['running']:
            duration += int((monotonic() - self.parent.received) * 1000)
        prefix = f"{'▾' if self.expanded else '▸'} Flow{spinner}"
        status = Text()
        if flow['status'] == 'paused':
            blocker = next((node['name'] for node in flow['nodes'] if node['status'] == 'blocked'), '')
            status.append(f'Paused at {blocker}' if blocker else 'Paused')
        elif flow['status'] == 'error':
            status.append('Error', f'{SLOP_COLOR} on {BACKGROUND_COLOR}')
        elif flow['status'] == 'cancelled':
            status.append('Cancelled')
        count = len(flow['nodes'])
        progress = f"{flow['completed']}/{count}"
        jobs = f"{progress} {'job' if count == 1 else 'jobs'}"
        title = Text.assemble(prefix, ' • ', flow['name'], ' • ', status, ' • ' if status else '',
                              jobs, ' • ', format_duration(duration), no_wrap=True)
        width = self.content_size.width
        if width and title.cell_len > width:
            suffix = Text.assemble(status, ' ', progress) if status else Text(f'{progress} {format_duration(duration)}')
            name = Text(flow['name'])
            name.truncate(max(1, width - Text(prefix).cell_len - suffix.cell_len - 2), overflow='ellipsis')
            title = Text.assemble(prefix, ' ', name, ' ', suffix, no_wrap=True)
            title.truncate(width, overflow='ellipsis')
        return title


class FlowGraph(Vertical, can_focus=True):
    ALLOW_SELECT = False
    BINDINGS = [Binding('up,left', 'move(-1)'), Binding('down,right', 'move(1)'),
                Binding('enter', 'read'), Binding('escape', 'close')]

    def __init__(self):
        super().__init__()
        self.selected = None
        self.diagram = Static()
        self.viewport = ScrollableContainer(self.diagram)
        self.viewport.can_focus = False
        self.details = Static()

    def compose(self):
        yield self.viewport
        yield self.details

    def sync(self, nodes):
        self.nodes = {node['id']: node for node in nodes}
        self.lines = list(graph_lines(nodes))
        self.order = [key for key, _ in self.lines if key]
        if self.selected not in self.nodes:
            self.selected = self.order[0]
        self.paint_graph()

    def on_resize(self):
        if self.display:
            self.paint_graph()

    def paint_graph(self):
        width = self.content_size.width
        if not width:
            return
        # Reserve room for labels on narrow screens. Only truly wide forks need a scrollbar.
        lanes = min(max(len(line) for _, line in self.lines), max(1, width - 24))
        text = Text(no_wrap=True, overflow='ellipsis')
        clipped = False
        for key, line in self.lines:
            if not key:
                text.append(f'  {line}\n', MUTED_COLOR)
                continue
            node = self.nodes[key]
            marker, color = STATES[node['status']]
            selected = key == self.selected
            start = len(text)
            text.append('› ' if selected else '  ', 'bold')
            left, right = line.rstrip().ljust(lanes).split('*')
            text.append(left, MUTED_COLOR).append(marker, color).append(right + ' ', MUTED_COLOR)
            state = node['status'].capitalize()
            name = Text(node['name'], style='bold' if selected else '')
            available = width - len(left) - len(right) - len(state) - 7
            if selected:
                clipped = name.cell_len > available
            name.truncate(max(5, available), overflow='ellipsis')
            text.append(name).append(f'  {state}', color)
            text.stylize(Style(meta={'node': key}), start)
            text.append('\n')
        text.rstrip()
        self.diagram.update(text)
        node = self.nodes[self.selected]
        details = Text()
        if clipped:
            label = Text(node['name'])
            label.truncate(max(1, width - len(node['status']) - 4), overflow='ellipsis')
            details.append(f'  {label.plain}  ', 'bold')
            color = STATES[node['status']][1] if node['status'] in ('success', 'error') else None
            details.append(node['status'].capitalize() + '\n', Style(bold=True, color=color))
        if node.get('preview'):
            preview = Text('  ' + ' '.join(node['preview'].split()))
            preview.truncate(width, overflow='ellipsis')
            details.append(preview).append('\n')
        details.append('  ↑↓ Select' if width >= 36 else '  ↑↓', MUTED_COLOR)
        if node.get('job'):
            details.append(' · ', MUTED_COLOR).append('Enter Read', Style(color=MISC_MD, meta={'read': True}))
        details.append(' · ', MUTED_COLOR).append('Esc Close', Style(color=MUTED_COLOR, meta={'close': True}))
        self.details.update(details)

    def action_move(self, step):
        index = self.order.index(self.selected) + step
        if 0 <= index < len(self.order):
            self.selected = self.order[index]
            self.paint_graph()
            row = next(i for i, (key, _) in enumerate(self.lines) if key == self.selected)
            column = self.lines[row][1].index('*') + 2
            self.viewport.scroll_to_region(Region(column, row, 1, 1), animate=False)

    def action_read(self):
        from .subsessions import SubsessionReader
        job = self.nodes[self.selected].get('job')
        if job:
            drawer = self.parent
            self.app.push_screen(SubsessionReader(drawer.window, drawer.send, drawer.summary['turn'], job))

    def action_close(self):
        self.parent.toggle.action_toggle()

    def on_click(self, event):
        event.stop()
        self.focus()
        meta = event.style.meta
        key = meta.get('node')
        if meta.get('close'):
            self.action_close()
        elif meta.get('read') or key == self.selected:
            self.action_read()
        elif key:
            self.selected = key
            self.paint_graph()


class FlowDrawer(Vertical):
    DEFAULT_CSS = """
    FlowDrawer { height: auto; }
    FlowDrawer > FlowToggle { height: 1; margin: 0 1 0 3; color: $muted; pointer: pointer; }
    FlowDrawer > FlowToggle:focus { background: $depth-md; }
    FlowDrawer > FlowGraph { height: auto; margin: 0 1 0 5; pointer: pointer; }
    FlowGraph > ScrollableContainer { height: auto; max-height: 50vh; scrollbar-size: 1 1; }
    FlowGraph > ScrollableContainer Static { width: auto; min-width: 100%; }
    """

    def __init__(self, summary, window, send):
        super().__init__()
        self.summary = summary
        self.window, self.send = window, send
        self.received = monotonic()
        self.toggle = FlowToggle()
        self.body = FlowGraph()
        self.body.display = False
        self.timer = None

    def compose(self):
        yield self.toggle
        yield self.body

    def on_mount(self):
        self.timer = self.set_interval(.2, self.tick, pause=True)
        self.sync(self.summary)

    def sync(self, summary):
        self.summary = summary
        self.received = monotonic()
        if self.timer:
            if summary['running']:
                self.timer.resume()
            else:
                self.timer.pause()
            self.tick()
        if self.body.display:
            self.body.sync(summary['nodes'])

    def tick(self):
        self.toggle.set_spinner(int(monotonic() * 5))
        self.toggle.refresh()

    def on_activity_toggle_toggled(self, event):
        event.stop()
        self.body.display = self.toggle.expanded = not self.toggle.expanded
        self.toggle.refresh()
        if self.body.display:
            self.body.sync(self.summary['nodes'])
            self.body.focus()
        else:
            self.toggle.focus()
