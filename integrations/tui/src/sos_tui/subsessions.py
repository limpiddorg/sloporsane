"""Independent turn drawer and read-only view over the parent's history transport."""

from time import monotonic

from rich.text import Text
from textual import work
from textual.containers import Horizontal, Vertical
from textual.screen import ModalScreen
from textual.widgets import Button, Input, Static, Switch

from .dialog_screen import DialogScreen
from .discussion_flow import FlowDrawer, caller_flows
from .implementation_review_chat import ImplementationReviewChat
from .manual_approval import CompactActionButton
from .turn_activity import ActivityToggle, format_duration


def metrics(item, delta):
    duration = item['duration_ms'] + (delta if item['running'] else 0)
    count = item['messages']
    return f"{format_duration(duration)} • {count} {'message' if count == 1 else 'messages'}"


class SubsessionSettings(DialogScreen):
    DEFAULT_CSS = """
    SubsessionSettings .popup-dialog { max-width: 62; overflow-y: auto; }
    SubsessionSettings Horizontal, SubsessionSettings #depth-row { height: auto; }
    SubsessionSettings .popup-heading { width: 1fr; margin-top: 1; }
    SubsessionSettings Button { margin: 1 0; }
    """

    def __init__(self, info):
        super().__init__()
        self.toggle = Switch(info['subsessions_enabled'])
        self.depth = Input(str(info['max_subsession_depth']), type='integer')
        self.notice = Static('Tab Next · Space Toggle · Esc Close', classes='popup-status', markup=False)
        self.request_id = None

    def compose(self):
        with Vertical(classes='popup-dialog'):
            with Horizontal():
                yield Static('Subsessions', classes='popup-heading')
                yield self.toggle
            yield Static('Allow up to eight parallel tasks per agent from the next turn.', classes='popup-status')
            with Vertical(id='depth-row'):
                yield Static('Maximum subsessions depth')
                yield self.depth
                yield Static('At 1, only the main agent can delegate.', classes='popup-status')
            yield Button('Save')
            yield self.notice

    def on_mount(self):
        self.query_one('#depth-row').display = self.toggle.value

    def on_switch_changed(self, event):
        self.query_one('#depth-row').display = event.value

    async def on_input_submitted(self):
        await self.on_button_pressed()

    async def on_button_pressed(self):
        if self.request_id:
            return
        payload = {'type': 'subsessions.configure', 'enabled': self.toggle.value}
        if self.toggle.value:
            try:
                depth = int(self.depth.value)
                if depth < 1:
                    raise ValueError
            except ValueError:
                self.notice.update('Enter a positive integer.')
                self.depth.focus()
                return
            payload['max_depth'] = depth
        self.app.request_number += 1
        self.request_id = str(self.app.request_number)
        self.notice.update('Saving…')
        try:
            await self.app.client.send(dict(payload, requestId=self.request_id))
        except (OSError, ValueError) as error:
            self.fail(str(error))

    def fail(self, error):
        self.request_id = None
        self.notice.update(error)


class SubsessionToggle(ActivityToggle):
    def render(self):
        drawer = self.parent
        summary = drawer.summary
        count = len(drawer.roots)
        spinner = f" {self.spinner}" if summary['running'] else ''
        return Text(f"{'▾' if self.expanded else '▸'} Subsessions{spinner} • {count} {'subsession' if count == 1 else 'subsessions'}"
                    f" • {metrics(summary, drawer.delta())}", no_wrap=True, overflow='ellipsis')


class SubsessionBranch(Static, can_focus=True):
    BINDINGS = ActivityToggle.BINDINGS
    FOCUS_ON_CLICK = False
    ALLOW_SELECT = False

    def __init__(self, drawer, key):
        super().__init__(name=key, classes='sub-name')
        self.drawer = drawer

    def on_click(self, event):
        event.stop()
        self.action_toggle()

    def action_toggle(self):
        self.drawer.open_branches ^= {self.name}
        self.drawer.show_branches()


class SubsessionRow(Horizontal):
    def __init__(self, drawer, key, depth, branch):
        self.label = SubsessionBranch(drawer, key) if branch else Static(classes='sub-name')
        self.metrics = Static(classes='sub-metrics')
        self.read = CompactActionButton('Read', name=key)
        super().__init__(self.label, self.metrics, self.read)
        self.styles.padding = (0, 1, 0, 5 + min(depth, 4) * 2)


class SubsessionDrawer(Vertical):
    DEFAULT_CSS = """
    SubsessionDrawer, SubsessionDrawer > Vertical { height: auto; }
    SubsessionDrawer > SubsessionToggle { height: 1; margin: 0 1 0 3; color: $muted; pointer: pointer; }
    SubsessionRow { height: 1; }
    SubsessionBranch { pointer: pointer; }
    SubsessionBranch:focus { background: $depth-md; }
    SubsessionDrawer .sub-name { width: 1fr; height: 1; }
    SubsessionDrawer .sub-metrics { width: auto; margin: 0 1; color: $muted; }
    """

    def __init__(self, summary, window, send):
        super().__init__()
        self.summary = summary
        self.window, self.send = window, send
        self.received = monotonic()
        self.toggle = SubsessionToggle()
        self.body = Vertical()
        self.body.display = False
        self.open_branches = set()
        self.by_parent = {}
        for item in summary['items']:
            self.by_parent.setdefault(item.get('parentId') or None, []).append(item['id'])
        self.roots = self.by_parent.get(None, [])
        self.rows = {}
        self.timer = None

    def compose(self):
        yield self.toggle
        with self.body:
            # Keep Textual's layout flat even for deeply nested delegations.
            pending = [(key, 0) for key in reversed(self.roots)]
            while pending:
                key, depth = pending.pop()
                children = self.by_parent.get(key, [])
                self.rows[key] = SubsessionRow(self, key, depth, bool(children))
                yield self.rows[key]
                pending.extend((child, depth + 1) for child in reversed(children))

    def on_mount(self):
        self.timer = self.set_interval(.2, self.tick, pause=True)
        self.sync(self.summary)

    def delta(self):
        return int((monotonic() - self.received) * 1000)

    def sync(self, summary):
        self.summary = summary
        self.received = monotonic()
        if self.timer is None:
            return
        if summary['running']:
            self.timer.resume()
        else:
            self.timer.pause()
        self.show_branches()

    def show_branches(self):
        for key, row in self.rows.items():
            for child in self.by_parent.get(key, ()):
                self.rows[child].display = row.display and key in self.open_branches
        self.tick()

    def tick(self):
        delta = self.delta()
        self.toggle.set_spinner(int(monotonic() * 5))
        self.toggle.refresh()
        if self.body.display:
            for item in self.summary['items']:
                key = item['id']
                row = self.rows.get(key)
                if row is None or not row.display:
                    continue
                arrow = ('▾ ' if key in self.open_branches else '▸ ') if key in self.by_parent else '  '
                label = Text(f"{arrow}{item['name']}", no_wrap=True, overflow='ellipsis')
                if item['running']:
                    # Keep the spinner visible even when the name is ellipsized.
                    if row.label.size.width > 2:
                        label.truncate(row.label.size.width - 2, overflow='ellipsis')
                    label.append(f' {self.toggle.spinner}')
                row.label.update(label)
                row.metrics.update(Text(f'• {metrics(item, delta)}'))

    def on_activity_toggle_toggled(self, event):
        event.stop()
        self.body.display = self.toggle.expanded = not self.toggle.expanded
        self.tick()

    def on_button_pressed(self, event: Button.Pressed):
        event.stop()
        item = next(row for row in self.summary['items'] if row['id'] == event.button.name)
        flows = caller_flows(self.summary, item['id'])
        self.app.push_screen(SubsessionReader(self.window, self.send, self.summary['turn'], item, flows))


class SubsessionReader(ModalScreen):
    """Full-screen history. Isolate parent key bindings, including cancel and send."""
    BINDINGS = [('escape', 'back', 'Back')]
    DEFAULT_CSS = """
    SubsessionReader { background: $background; }
    SubsessionReader > Horizontal { height: 1; padding: 0 1; }
    SubsessionReader > Horizontal Static { margin-left: 2; height: 1; width: 1fr; text-style: bold; }
    SubsessionReader > .running { height: 1; text-align: right; padding-right: 1; color: $muted; }
    """

    def __init__(self, window, send, turn, item, flows=()):
        super().__init__()
        self.window, self.send = window, send
        self.turn, self.item = turn, item
        self.flows = list(flows)
        self.loaded_revision = None
        self.chat = ImplementationReviewChat(subsession=True, classes='conversation-history')
        self.back = CompactActionButton('← Back')
        self.spinner = Static('', classes='running', markup=False)
        self.notice = Static('Loading…', markup=False)
        self.loading_history = False

    def compose(self):
        yield Horizontal(self.back, Static(Text(self.item['name'], no_wrap=True, overflow='ellipsis')))
        yield self.notice
        yield self.chat
        yield self.spinner

    def on_mount(self):
        self.timer = self.set_interval(.2, self.tick, pause=True)
        self.request_load()

    def tick(self):
        frames = ActivityToggle.SPINNER_FRAMES
        self.spinner.update(frames[int(monotonic() * 5) % len(frames)])

    def sync(self, summary):
        if summary['turn'] != self.turn:
            return
        item = next((row for row in summary.get('items', []) if row['id'] == self.item['id']), None)
        if item is None:
            item = next((node['job'] for flow in summary.get('flows', []) for node in flow['nodes']
                         if node.get('job') and node['job']['id'] == self.item['id']), None)
        flows = caller_flows(summary, self.item['id'])
        if item and (item['revision'] != self.item['revision'] or flows != self.flows):
            self.item, self.flows = item, flows
            self.request_load()

    def flow_drawers(self, records, flows):
        # A follow-up includes the earlier turns' transcripts. Their job reads
        # must still use the turn in which the graph actually ran.
        graphs = {}
        for record in records:
            summary = record.get('subsessions')
            if summary and summary['turn'] != self.turn:
                for flow in caller_flows(summary, self.item['id']):
                    graphs[flow['turn'], flow['id']] = flow
        for flow in flows:
            graphs[self.turn, flow['id']] = flow
        previous = {(d.summary['turn'], d.summary['id']): d for d in self.chat.query(FlowDrawer)}
        drawers = {}
        for key, flow in graphs.items():
            drawer = previous.get(key)
            if drawer is None:
                drawer = FlowDrawer(flow, self.window, self.send)
            elif drawer.summary != flow:
                drawer.sync(flow)
            offset = None if flow['running'] else flow.get('afterOffset')
            drawers.setdefault(offset, []).append(drawer)
        return drawers

    def request_load(self):
        self.spinner.display = self.item['running']
        if self.spinner.display:
            self.chat.started_at = monotonic() - self.item['duration_ms'] / 1000
            self.tick()
            self.timer.resume()
        else:
            self.timer.pause()
        if not self.loading_history:
            self.loading_history = True
            self.load()

    @work
    async def load(self):
        try:
            while self.is_mounted:
                item = self.item
                records = self.chat.rendered_records
                changed = self.loaded_revision != item['revision']
                if changed:
                    page = await self.window.request(self.send, type='session.subsession', anchor=self.turn,
                                                     groupId=item['id'], offset=len(records))
                    if page['purpose'] != 'subsession' or page['groupId'] != item['id']:
                        raise ValueError('Mismatched subsession history')
                    self.notice.display = False
                    records = records + page['messages']
                flows = self.flows
                drawers = self.flow_drawers(records, flows)
                if changed or drawers != self.chat.flow_drawers:
                    await self.chat.show_records(records, item['running'], drawers)
                self.loaded_revision = item['revision']
                if item is self.item and flows is self.flows:
                    break
        except (ValueError, OSError) as error:
            self.notice.update(str(error))
            self.notice.display = True
        finally:
            self.loading_history = False

    def action_back(self):
        self.dismiss()

    def on_button_pressed(self, event: Button.Pressed):
        event.stop()
        if event.button is self.back:
            self.action_back()
