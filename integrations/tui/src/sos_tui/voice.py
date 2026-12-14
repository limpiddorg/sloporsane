"""Capture locally; the connected daemon owns models, credentials and transcription."""

import base64
import math
from time import monotonic
from uuid import uuid4

from textual.app import ComposeResult
from textual.binding import Binding
from textual.containers import VerticalScroll
from textual.widgets import OptionList, Static
from textual.widgets.option_list import Option

from .dialog_screen import DialogScreen, dialog_row
from .message_input import MessageInput


SAMPLE_RATE = 16000
LIMIT = 60
LANGUAGES = ('auto', 'fr', 'en', 'de', 'it', 'es', 'pt')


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
            remaining = LIMIT * SAMPLE_RATE * 2 - len(self.data)
            self.data.extend(samples.tobytes()[:remaining])

    def close(self):
        self.device.close()


class VoiceScreen(DialogScreen):
    BINDINGS = [Binding('escape', 'back'), Binding('f8', 'finish'), Binding('delete', 'delete_model')]
    DEFAULT_CSS = 'VoiceScreen .popup-list { height: auto; max-height: 12; }'

    def __init__(self, entry: MessageInput | None = None):
        super().__init__()
        self.entry = entry
        self.microphone = None
        self.pending = ''
        self.catalog = {}
        self.deleting = ''
        self.model = ''

    def compose(self) -> ComposeResult:
        with VerticalScroll(classes='popup-dialog'):
            yield Static('Dictation' if self.entry else 'Voice settings', classes='popup-heading')
            if not self.entry:
                yield Static('Models download from Hugging Face to the connected daemon. Cloud dictation sends '
                             'audio to the selected provider using its /connect API key.', classes='popup-status')
                yield OptionList(classes='popup-list')
            yield Static('Opening microphone…' if self.entry else 'Loading…', id='voice-notice', markup=False)
            yield Static('F8 Stop and transcribe · Esc Discard' if self.entry else
                         'Enter Select · Del Remove installed model · Esc Back · F8 Dictate in a draft', classes='popup-status')

    async def on_mount(self):
        if not self.entry:
            self.call_after_refresh(self.request, 'voice.get')
            return
        self.session = self.app.session_id
        self.original = self.entry.text
        voice = self.app.runtime_info['voice']
        self.model = voice['model']
        self.label = ('Cloud · ' if voice['cloud'] else '') + voice['name']
        try:
            self.microphone = Microphone()
        except Exception:
            self.notice('Could not open the microphone. Check the audio device and terminal permissions. Esc to close.')
            return
        self.started = monotonic()
        self.set_interval(0.1, self.tick)
        await self.tick()

    def notice(self, value):
        self.query_one('#voice-notice', Static).update(value)

    async def tick(self):
        if not self.microphone:
            return
        if self.app.screen is not self:
            self.stop_capture()
            self.notice('Dictation interrupted. Esc to close.')
            return
        seconds = int(monotonic() - self.started)
        if seconds >= LIMIT:
            await self.action_finish()
            return
        bars = self.microphone.level
        self.notice(f'Recording · {self.label} · {seconds}s / {LIMIT}s   ' + '▮' * bars + '·' * (12 - bars))

    def stop_capture(self):
        if self.microphone:
            self.microphone.close()
            self.microphone = None

    def on_unmount(self):
        self.stop_capture()

    async def action_finish(self):
        if self.microphone:
            data = self.microphone.data
            self.stop_capture()
            if not data:
                self.notice('No audio captured. Esc to close.')
                return
            self.notice('Transcribing…')
            await self.request('voice.transcribe', model=self.model, pcm=base64.b64encode(data).decode('ascii'))

    async def action_back(self):
        self.stop_capture()
        if self.deleting:
            self.deleting = ''
            self.render_models()
            return
        if self.entry and self.pending and self.app.connected:
            self.pending = ''  # Ignore a completion racing the abort write.
            try:
                await self.app.client.send({'type': 'voice.abort', 'requestId': 'voice:' + uuid4().hex})
            except (OSError, ValueError):
                pass
        self.dismiss()

    async def request(self, kind, **fields):
        if self.pending or not self.is_mounted or self.app.screen is not self or not self.app.connected:
            return
        self.pending = 'voice:' + uuid4().hex
        try:
            await self.app.client.send({'type': kind, 'requestId': self.pending, **fields})
        except (OSError, ValueError) as error:
            self.pending = ''
            self.notice(str(error))

    def receive(self, event):
        if not self.pending or event.get('requestId') != self.pending:
            return
        self.pending = ''
        if event['type'] == 'request.failed':
            self.notice(event['error'])
        elif event['type'] == 'voice.transcribed':
            entry = self.entry
            if (self.app.screen is not self or self.session != self.app.session_id or not entry.is_attached
                    or not all(parent.display for parent in entry.ancestors) or not entry.display
                    or entry.disabled or entry.read_only or entry.text != self.original):
                self.notice('The draft changed. Dictation discarded. Esc to close.')
                return
            entry.insert_dictation(event['text'])
            self.dismiss()
        elif event['type'] == 'voice.state':
            self.catalog = event
            self.render_models()
            if event['downloading']:
                self.set_timer(0.6, self.refresh_progress)

    async def refresh_progress(self):
        if self.catalog.get('downloading') and not self.deleting:
            await self.request('voice.get')

    def render_models(self):
        catalog = self.catalog
        voice = catalog['info']['voice']
        listing = self.query_one(OptionList)
        index = listing.highlighted or 0
        options = []
        for model in catalog['models']:
            label = 'Cloud API' if model['cloud'] else f"{math.ceil(model['bytes'] / 1048576)} MiB"
            if catalog['downloading'] == model['id']:
                label = f"{catalog['received'] * 100 // model['bytes']}%"
                action = 'Cancel'
            elif model['id'] == voice['model']:
                action = 'Active'
            elif model['installed'] or model['cloud']:
                action = 'Use'
            else:
                action = 'Download'
            options.append(Option(dialog_row(model['name'], action, label), id=model['id']))
        options.append(Option(dialog_row('Language', voice['language']), id='language'))
        options.append(Option(dialog_row('Dictation', 'Disable' if voice['model'] else 'Off'), id='off'))
        listing.clear_options().add_options(options)
        listing.highlighted = index
        listing.focus()
        self.notice(catalog['downloadError'] or 'Shared by all clients. Select Language to cycle. '
                    'On CPU, start with Base and choose a language. Turbo can take several minutes.')

    def action_delete_model(self):
        listing = self.query(OptionList).first() if not self.entry else None
        if not listing or self.pending or listing.highlighted is None or listing.highlighted >= len(self.catalog['models']):
            return
        model = self.catalog['models'][listing.highlighted]
        if model['installed'] and self.catalog['info']['voice']['model'] != model['id']:
            self.deleting = model['id']
            self.notice(f"Delete {model['name']} from this daemon? Enter Delete · Esc Keep")

    async def on_option_list_option_selected(self, event: OptionList.OptionSelected):
        if self.pending:
            return
        choice = event.option.id
        voice = self.catalog['info']['voice']
        language = voice['language']
        if self.deleting:
            model, self.deleting = self.deleting, ''
            if choice == model:
                await self.request('voice.delete', model=model)
            else:
                self.render_models()
        elif choice == 'language':
            index = LANGUAGES.index(language) if language in LANGUAGES else -1
            await self.request('voice.select', model=voice['model'], language=LANGUAGES[(index + 1) % len(LANGUAGES)])
        elif choice == 'off':
            await self.request('voice.select', model='', language=language)
        elif choice == self.catalog['downloading']:
            await self.request('voice.cancel', model=choice)
        else:
            item = next(model for model in self.catalog['models'] if model['id'] == choice)
            if item['installed'] or item['cloud']:
                await self.request('voice.select', model=choice, language=language)
            else:
                await self.request('voice.download', model=choice)
