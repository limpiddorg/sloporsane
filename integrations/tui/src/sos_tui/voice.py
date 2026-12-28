"""Local dictation. Only the editable draft is shared with the rest of the TUI."""

import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
from pathlib import Path
import struct
import tempfile
from threading import Event
from time import monotonic
from urllib.request import urlopen

from rich.text import Text
from textual import events
from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import Vertical, VerticalScroll
from textual.widgets import OptionList, Rule, Static
from textual.widgets.option_list import Option

from .config import MUTED_COLOR
from .daemon_targets import atomic_text, xdg
from .dialog_screen import DialogScreen, dialog_row
from .message_input import MessageInput
from .worktree_delete_screen import DeleteScreen

SAMPLE_RATE = 16000
LIMIT = 300
PCM_BYTES_PER_SECOND = SAMPLE_RATE * 2
MAX_BYTES = LIMIT * PCM_BYTES_PER_SECOND
PREVIEW_INTERVAL = 2 * PCM_BYTES_PER_SECOND
PREVIEW_WINDOW = 12 * PCM_BYTES_PER_SECOND
LANGUAGES = {'auto': 'Automatic', 'fr': 'French', 'en': 'English', 'de': 'German',
             'it': 'Italian', 'es': 'Spanish', 'pt': 'Portuguese'}
PACKAGE = Path(__file__).resolve().parent


def catalog():
    path = PACKAGE / 'whisper.json'
    if not path.exists():
        path = PACKAGE.parents[2] / 'voice/catalog/whisper.json'
    return json.loads(path.read_text(encoding='utf-8'))


def model_file(model):
    return xdg('XDG_DATA_HOME', '.local/share') / 'tui/voice' / model['file']


def installed(model):
    path = model_file(model)
    try:
        return not path.is_symlink() and path.is_file() and path.stat().st_size == model['bytes']
    except OSError:
        return False


def preferences():
    return xdg('XDG_CONFIG_HOME', '.config') / 'tui-voice.json'


def download(model, cancelled, progress):
    target = model_file(model)
    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    digest = hashlib.sha256()
    size = 0
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            with urlopen(catalog()['source'] + model['file'], timeout=30) as response:
                while not cancelled.is_set() and (chunk := response.read(256 * 1024)):
                    size += len(chunk)
                    if size > model['bytes']:
                        raise ValueError('Unexpected model size.')
                    digest.update(chunk)
                    output.write(chunk)
                    progress(size * 100 // model['bytes'])
            output.close()
            if cancelled.is_set():
                return
            if size != model['bytes'] or digest.hexdigest() != model['sha256']:
                raise ValueError('Model verification failed. Try downloading again.')
            temporary.replace(target)
        finally:
            temporary.unlink(missing_ok=True)


@asynccontextmanager
async def whisper(model, language):
    path = model_file(model)

    def verify():
        with path.open('rb') as stream:
            return hashlib.file_digest(stream, 'sha256').hexdigest() == model['sha256']

    if not await asyncio.to_thread(verify):
        raise ValueError('Invalid model. Disable it, remove it and download it again in /voice.')
    binary = PACKAGE / 'bin/sos-voice'
    if not binary.is_file():
        raise ValueError('Local dictation engine missing. Rebuild the SOS terminal bundle.')
    process = await asyncio.create_subprocess_exec(
        binary, path, language, '--live', stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
    try:
        yield process
    except (BrokenPipeError, ConnectionResetError, asyncio.IncompleteReadError) as error:
        raise ValueError('Could not run Whisper. Try a smaller model.') from error
    finally:
        if process.returncode is None:
            process.kill()
            await process.wait()


async def transcribe(process, data, *, preview=False):
    if not preview:
        process.stdin.write(struct.pack('=I', 0))
        text, _ = await process.communicate(data)
        if process.returncode:
            raise ValueError('Could not run Whisper. Try a smaller model.')
        return text.decode('utf-8').strip()
    process.stdin.write(struct.pack('=I', len(data)))
    process.stdin.write(data)
    await process.stdin.drain()
    size, = struct.unpack('=I', await process.stdout.readexactly(4))
    return (await process.stdout.readexactly(size)).decode('utf-8').strip()


class Microphone:
    def __init__(self):
        import miniaudio

        self.data = bytearray()
        self.level = 0
        self.device = miniaudio.CaptureDevice(nchannels=1, sample_rate=SAMPLE_RATE, buffersize_msec=80)
        try:
            if self.device.backend.lower() == 'null':
                raise OSError('No microphone')
            capture = self.capture()
            next(capture)
            self.device.start(capture)
        except Exception:
            self.device.close()
            raise

    def capture(self):
        while True:
            samples = yield
            self.level = min(12, max(map(abs, samples), default=0) // 768)
            remaining = MAX_BYTES - len(self.data)
            self.data.extend(samples.tobytes()[:remaining])

    def close(self):
        self.device.close()


class VoiceScreen(DialogScreen):
    BINDINGS = [Binding('escape', 'back'), Binding('f8', 'finish'), Binding('delete', 'delete_model')]
    DEFAULT_CSS = """
    VoiceScreen .popup-picker { margin: 1 0; }
    VoiceScreen .popup-list { height: auto; max-height: 12; }
    VoiceScreen .popup-list > .option-list--separator { color: $muted; }
    VoiceScreen .popup-section, VoiceScreen #voice-help { margin-top: 1; }
    VoiceScreen #voice-preview { height: auto; max-height: 4; margin-top: 1; scrollbar-size: 1 1; }
    VoiceScreen.compact .popup-dialog { padding: 0 1; }
    VoiceScreen.compact .popup-picker, VoiceScreen.compact #voice-help { margin: 0; }
    """

    def __init__(self, entry: MessageInput | None = None):
        super().__init__()
        self.models = catalog()['models']
        try:
            config = json.loads(preferences().read_text(encoding='utf-8'))
            if not isinstance(config, dict):
                config = {}
        except (OSError, ValueError):
            config = {}
        language = config.get('language')
        self.language = language if isinstance(language, str) and language in LANGUAGES else 'auto'
        self.model = next((m for m in self.models if m['id'] == config.get('model') and installed(m)), None)
        self.entry = entry if self.model else None
        self.microphone = self.worker = self.downloading = None
        self.cancelled = Event()
        self.updated = asyncio.Event()
        self.previewed = 0
        self.percent = 0

    def compose(self) -> ComposeResult:
        with VerticalScroll(classes='popup-dialog'):
            yield Static('Dictation' if self.entry else 'Voice', classes='popup-heading')
            if self.entry:
                yield Static(f"{self.model['name']} · {LANGUAGES[self.language]}", classes='popup-section')
            else:
                with Vertical(classes='popup-picker'):
                    yield Static('Local dictation', classes='popup-columns')
                    yield Rule(line_style='solid', classes='popup-separator')
                    yield OptionList(classes='popup-list')
            yield Static('Opening microphone…' if self.entry else '', id='voice-notice', markup=False)
            if self.entry:
                with VerticalScroll(id='voice-preview'):
                    yield Static('', markup=False)
            yield Static('', id='voice-help', classes='popup-status', markup=False)

    def on_resize(self, event: events.Resize):
        self.set_class(event.size.height < 24, 'compact')

    def on_mount(self):
        if not self.entry:
            self.render_models(initial=True)
            return
        self.session = self.app.session_id
        self.original = self.entry.text
        try:
            self.microphone = Microphone()
        except Exception:
            self.notice('Could not open the microphone. Check the audio device and terminal permissions.', 'Esc Close')
            return
        self.query_one('#voice-help', Static).update('F8 Stop · Esc Discard')
        self.started = monotonic()
        self.worker = self.run_worker(self.recognize(self.microphone.data))
        self.set_interval(0.1, self.tick)
        self.tick()

    def notice(self, value, help_text=None):
        self.query_one('#voice-notice', Static).update(value)
        if help_text is not None:
            self.query_one('#voice-help', Static).update(help_text)

    def tick(self):
        if not self.microphone:
            return
        if self.app.screen is not self:
            self.cancel()
            self.notice('Dictation interrupted.', 'Esc Close')
            return
        size = len(self.microphone.data)
        if size >= MAX_BYTES or monotonic() - self.started >= LIMIT:
            self.action_finish()
            return
        bars = self.microphone.level
        self.notice('Listening…   ' + '▮' * bars + '·' * (12 - bars))
        if size - self.previewed >= PREVIEW_INTERVAL:
            self.updated.set()

    def close_microphone(self):
        if self.microphone:
            self.microphone.close()
            self.microphone = None

    def cancel(self):
        self.close_microphone()
        for preview in self.query('#voice-preview'):
            preview.display = False
        self.cancelled.set()
        if self.worker:
            self.worker.cancel()

    def on_unmount(self):
        self.cancel()

    def action_finish(self):
        if self.microphone:
            self.close_microphone()
            self.notice('Transcribing locally…', 'Esc Cancel')
            self.updated.set()

    async def preview(self, process, data):
        # Coalesce updates while Whisper is busy. Only the final pass uses
        # the entire recording, never a concatenation of partial results.
        preview = self.query_one('#voice-preview', VerticalScroll)
        while self.microphone:
            await self.updated.wait()
            self.updated.clear()
            if not self.microphone:
                break
            self.previewed = len(data)
            partial = await transcribe(process, data[-PREVIEW_WINDOW:], preview=True)
            if self.microphone and partial:
                words = Text(partial)
                words.stylize(MUTED_COLOR, partial.rfind(' ') + 1)
                preview.query_one(Static).update(words)
                preview.scroll_end(animate=False)

    async def recognize(self, data):
        try:
            async with whisper(self.model, self.language) as process:
                await self.preview(process, data)
                text = await transcribe(process, data) if data else ''
            if not text:
                raise ValueError('No speech detected.')
            entry = self.entry
            if self.cancelled.is_set():
                return
            if (self.app.screen is not self or self.session != self.app.session_id or not entry.is_attached
                    or not all(parent.display for parent in entry.ancestors) or not entry.display
                    or entry.disabled or entry.read_only or entry.text != self.original):
                raise ValueError('The draft changed. Dictation discarded.')
            entry.insert_dictation(text)
            self.dismiss()
        except (OSError, ValueError) as error:
            self.close_microphone()
            self.query_one('#voice-preview').display = False
            self.notice(str(error), 'Esc Close')

    def action_back(self):
        self.cancel()
        self.dismiss()

    def render_models(self, *, initial=False):
        listing = self.query_one(OptionList)
        index = self.models.index(self.model) if initial and self.model else listing.highlighted or 0
        options = []
        for model in self.models:
            label = f"{model['name']} · {round(model['bytes'] / 1e6)} MB"
            if model['id'] == 'small':
                label += ' · Recommended'
            status = 'Current' if model == self.model else 'Installed' if installed(model) else ''
            if model == self.downloading:
                status = 'Cancel'
            options.append(Option(dialog_row(label, status, status_width=len(status)), id=model['id']))
        options.append(None)
        options.append(Option(dialog_row('Language', LANGUAGES[self.language]), id='language'))
        options.append(Option(dialog_row('Dictation', 'On' if self.model else 'Off'), id='off'))
        listing.clear_options().add_options(options)
        listing.highlighted = index
        listing.focus()
        self.notice('Press F8 in a draft to dictate. Audio stays on this device.' if self.model else
                    'Models from Hugging Face. Audio stays on this device.')

    def on_option_list_option_highlighted(self, event: OptionList.OptionHighlighted):
        choice = event.option.id
        actions = ['↑/↓ Select']
        if self.downloading:
            if choice == self.downloading['id']:
                actions.append('Enter Cancel')
        elif choice == 'language':
            actions.append('Enter Next language')
        elif choice == 'off':
            if self.model:
                actions.append('Enter Disable')
        else:
            model = self.models[event.option_index]
            if not installed(model):
                actions.append('Enter Download')
            elif model != self.model:
                actions.extend(['Enter Use', 'Del Delete'])
        actions.append('Esc Close')
        self.query_one('#voice-help', Static).update(' · '.join(actions))

    def save(self, model, language):
        atomic_text(preferences(), json.dumps({'model': model['id'] if model else '', 'language': language}))
        self.model, self.language = model, language

    async def install(self, model):
        self.percent = 0
        timer = self.set_interval(0.2, lambda: self.notice(f"Downloading {model['name']} · {self.percent}%"))
        try:
            await asyncio.to_thread(download, model, self.cancelled, lambda value: setattr(self, 'percent', value))
            if not self.cancelled.is_set():
                self.save(model, self.language)
            message = 'Download cancelled.' if self.cancelled.is_set() else 'Model ready. Press F8 in a draft to dictate.'
        except (OSError, ValueError) as error:
            message = f'Download failed: {error}'
        finally:
            timer.stop()
        self.downloading = None
        self.render_models()
        self.notice(message)

    def action_delete_model(self):
        if self.entry or self.downloading:
            return
        index = self.query_one(OptionList).highlighted
        if index is not None and index < len(self.models):
            model = self.models[index]
            if installed(model) and model != self.model:
                dialog = DeleteScreen('model', f"Remove {model['name']} from this device?")
                self.app.push_screen(dialog, lambda confirmed: self.remove_model(model) if confirmed else None)
            elif model == self.model:
                self.notice('Disable dictation or select another model before deleting this one.')

    def remove_model(self, model):
        try:
            model_file(model).unlink(missing_ok=True)
            self.render_models()
        except OSError as error:
            self.notice(str(error))

    def on_option_list_option_selected(self, event: OptionList.OptionSelected):
        choice = event.option.id
        model = next((m for m in self.models if m['id'] == choice), None)
        try:
            if self.downloading:
                if model == self.downloading:
                    self.cancelled.set()
                return
            if choice == 'language':
                codes = list(LANGUAGES)
                self.save(self.model, codes[(codes.index(self.language) + 1) % len(codes)])
            elif choice == 'off' or installed(model):
                self.save(model, self.language)
            else:
                self.cancelled = Event()
                self.downloading = model
                self.worker = self.run_worker(self.install(model))
            self.render_models()
        except OSError as error:
            self.notice(str(error))
