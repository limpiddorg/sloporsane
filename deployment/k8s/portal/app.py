from contextlib import asynccontextmanager, closing, nullcontext
from datetime import datetime
import hmac
from html import escape
import json
import logging
import os
from pathlib import Path
import re
import secrets
import ssl
from threading import BoundedSemaphore
import time
from typing import Annotated, Literal
from urllib.parse import parse_qs, urlsplit
from uuid import UUID

from anyio import from_thread
from argon2 import PasswordHasher
from argon2.exceptions import InvalidHashError, VerificationError
from authlib.integrations.starlette_client import OAuth, OAuthError
from authlib.jose.errors import JoseError
from fastapi import Depends, FastAPI, HTTPException, Request, WebSocket
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, PlainTextResponse, RedirectResponse, Response
from fastapi.security import APIKeyCookie
from fastapi.staticfiles import StaticFiles
import httpx
from kubernetes.client.exceptions import ApiException
from pydantic import BaseModel
from starlette.middleware.sessions import SessionMiddleware
from starlette.middleware.trustedhost import TrustedHostMiddleware
from starlette.requests import HTTPConnection

from sessions import PortalSessions
from terminal import TerminalSessions
from workloads import Worker, WorkerError, Workloads
from webapp import ASSETS, ManagedWeb
from hook_profiles import HookProfiles


LOGGER = logging.getLogger(__name__)
FRONTEND = Path(__file__).resolve().parent / 'frontend' / 'build'
SESSION_COOKIE = '__Host-sos'
OIDC_AGE = 3600
DEFAULT_SESSION_DURATION = 7 * 86400
FORM_LIMIT = 4096
SESSION_SCHEME = APIKeyCookie(name=SESSION_COOKIE, scheme_name='PortalSession', auto_error=False)
PASSWORDS = PasswordHasher(time_cost=2, memory_cost=19456, parallelism=1)
NATIVE_ISSUER = 'urn:sos:local-account'


class TokenLabel(BaseModel):
    id: str
    name: str
    prefix: str | None
    expires_at: int | None
    renewable: bool = False


class DaemonExit(BaseModel):
    finished_at: datetime | None
    reason: str
    exit_code: int


class DaemonRuntime(BaseModel):
    started_at: datetime | None
    restart_count: int
    last_exit: DaemonExit | None


class LogEntry(BaseModel):
    timestamp: datetime
    level: Literal['info', 'warning', 'error']
    message: str


PowerStatus = Literal['Stopped', 'Stopping', 'Starting', 'Ready', 'Error']


class Dashboard(BaseModel):
    vm_status: PowerStatus
    account: str
    csrf: str
    session_duration: int | None
    endpoint: str
    worker_name: str
    memory_limit: str | None
    memory_used: str | None
    disk_capacity: str | None
    status: PowerStatus
    runtime: DaemonRuntime | None
    tokens: list[TokenLabel]
    image: str
    images: list[str]
    volume: Literal['Present', 'Deleting', 'Missing']
    reset_pending: bool
    terminal_enabled: bool
    webapp_enabled: bool


class IssuedToken(BaseModel):
    token: str
    device_key: str | None = None


class ErrorResponse(BaseModel):
    error: str


def error_response(message, status):
    return JSONResponse({'error': message}, status_code=status)


async def action_form(request: Request) -> dict[str, str]:
    if request.headers.get('content-type', '').partition(';')[0].strip().lower() != 'application/x-www-form-urlencoded':
        raise HTTPException(415, 'Expected a URL-encoded form.')
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > FORM_LIMIT:
            raise HTTPException(413, 'Form is too large.')
        body.extend(chunk)
    try:
        fields = parse_qs(body.decode(), keep_blank_values=True, errors='strict', max_num_fields=16)
    except ValueError:
        raise HTTPException(400, 'Invalid action form.') from None
    if any(len(values) != 1 for values in fields.values()):
        raise HTTPException(400, 'Repeated form field.')
    return {key: values[0] for key, values in fields.items()}


def create_app(settings=None, workloads=None):
    settings = os.environ if settings is None else settings
    portal_url = settings['PORTAL_URL'].rstrip('/')
    issuer = settings.get('OIDC_ISSUER', '').rstrip('/')
    for value in filter(None, (portal_url, issuer)):
        url = urlsplit(value)
        if url.scheme != 'https' or not url.hostname or url.username or url.query or url.fragment:
            raise ValueError('Public portal and OIDC issuer URLs must use HTTPS')
    allowed = frozenset(email.strip().casefold() for email in settings.get('ALLOWED_EMAILS', '').split(',') if email.strip())
    accounts_path = settings.get('LOCAL_ACCOUNTS_FILE')
    accounts = json.loads(Path(accounts_path).read_text()) if accounts_path else {}
    if not isinstance(accounts, dict) or any(
        not name or name != name.strip().casefold() or not isinstance(digest, str) or not digest.startswith('$argon2id$')
        for name, digest in accounts.items()
    ):
        raise ValueError('Expected normalized account names and Argon2id hashes')
    if (issuer and not allowed) or (not issuer and not accounts) or len(settings['SESSION_KEY']) < 32:
        raise ValueError('Configure an authentication method and a session key of at least 32 characters')
    dummy_hash = PASSWORDS.hash(secrets.token_urlsafe(32)) if accounts else None
    password_slots = BoundedSemaphore(2)
    duration = settings.get('SESSION_DURATION_SECONDS', str(DEFAULT_SESSION_DURATION))
    if not re.fullmatch(r'[1-9][0-9]{0,7}', duration) or int(duration) > 400 * 86400:
        raise ValueError('SESSION_DURATION_SECONDS must be an integer between 1 and 34560000')
    password_age = int(duration)
    sessions = PortalSessions(settings.get('SESSION_DB_PATH', ':memory:'))
    signing_age = max(password_age, OIDC_AGE)

    @asynccontextmanager
    async def lifespan(app):
        with closing(sessions.db):
            async with hooks.inbox.running(hooks.deliver) if hooks else nullcontext():
                yield

    app = FastAPI(title='SOS Portal API', docs_url=None, redoc_url=None, redirect_slashes=False, lifespan=lifespan)
    app.add_middleware(SessionMiddleware, secret_key=settings['SESSION_KEY'], session_cookie=SESSION_COOKIE,
                       max_age=signing_age, https_only=True, same_site='lax')
    app.mount('/_app', StaticFiles(directory=FRONTEND / '_app', check_dir=False), name='assets')
    app.mount('/brand', StaticFiles(directory=FRONTEND / 'brand', check_dir=False), name='brand')
    manager = workloads if workloads is not None else Workloads.in_cluster(settings)
    terminal_enabled = settings.get('TERMINAL_ENABLED') == 'true'
    terminals = TerminalSessions(sessions) if terminal_enabled else None
    managed_web = ManagedWeb(sessions) if settings.get('WEB_IMAGE') else None
    hooks = None
    if settings.get('WEBHOOKS_FILE') or (managed_web and settings.get('SESSION_DB_PATH') not in (None, '', ':memory:')):
        def hook_worker(account):
            if account.method == 'password' and account.subject in accounts and account.email is None:
                return manager.worker(NATIVE_ISSUER, account.subject)
            if account.method == 'oidc' and issuer and account.email in allowed:
                return manager.worker(issuer, account.subject)
            raise ValueError('Webhook account not allowed')

        hooks = HookProfiles(settings, portal_url, managed_web, hook_worker)

    portal_authority = urlsplit(portal_url).netloc
    identity = None
    if issuer:
        ca_bundle = settings.get('REQUESTS_CA_BUNDLE')
        verify = ssl.create_default_context(cafile=ca_bundle) if ca_bundle else True
        identity = OAuth().register('identity', client_id=settings['OIDC_CLIENT_ID'],
                                    client_secret=settings['OIDC_CLIENT_SECRET'],
                                    server_metadata_url=f'{issuer}/.well-known/openid-configuration',
                                    client_kwargs={'scope': 'openid email', 'code_challenge_method': 'S256',
                                                   'timeout': 10, 'verify': verify})

    async def sign_out(request):
        if key := request.session.get('sid'):
            sessions.revoke(key)
            sessions.reschedule(key)
            if managed_web:
                await managed_web.release_tabs(key)
        request.session.clear()

    def sign_in(request, method, subject, account):
        request.session.clear()
        expiry = time.time() + (password_age if method == 'password' else OIDC_AGE)
        try:
            key = sessions.sign_in(expiry)
        except OverflowError:
            raise HTTPException(503, 'Sign-in is busy. Try again shortly.') from None
        request.session.update(method=method, subject=subject, email=account, csrf=secrets.token_urlsafe(32),
                               sid=key, expires_at=expiry)

    def renew(request):
        if request.session['method'] != 'password':
            return
        key = request.session['sid']
        expiry = sessions.renew(key, password_age)
        if not expiry:
            raise HTTPException(401, 'Sign in to continue.')
        request.session['expires_at'] = expiry
        from_thread.run_sync(sessions.reschedule, key)

    @app.middleware('http')
    async def protect(request, call_next):
        response = await call_next(request)
        # Starlette uses the same max_age for verifying and issuing cookies. Keep
        # the shorter method's browser lifetime in sync with its server deadline.
        cookie = response.headers.get('set-cookie', '')
        if cookie.startswith(SESSION_COOKIE + '='):
            age = password_age if request.session.get('method') == 'password' else OIDC_AGE
            response.headers['set-cookie'] = cookie.replace(f'Max-Age={signing_age};', f'Max-Age={age};')
        # The prerendered page carries SvelteKit's script hashes in its CSP meta tag.
        policy = "frame-ancestors 'none'"
        if request.url.path == '/webapp/' and response.status_code == 200:
            policy += "; default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'; img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; form-action 'self'; base-uri 'none'"
        elif request.url.path not in ('/', '/connection-keys', '/settings/profile', '/terminal', '/logs') or response.status_code != 200:
            policy += "; default-src 'none'; form-action 'self'; base-uri 'none'"
        response.headers.update({'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer',
                                 'X-Content-Type-Options': 'nosniff', 'Content-Security-Policy': policy})
        return response

    app.add_middleware(TrustedHostMiddleware, allowed_hosts=[urlsplit(portal_url).hostname], www_redirect=False)

    @app.exception_handler(HTTPException)
    async def portal_error(request, error):
        if request.url.path in ('/login', '/oidc/callback'):
            return PlainTextResponse(error.detail, status_code=error.status_code)
        return error_response(error.detail, error.status_code)

    @app.exception_handler(ApiException)
    async def kube_error(_request, error):
        if isinstance(error, WorkerError):
            return error_response(error.reason, error.status)
        if error.status == 409:
            return error_response('Daemon state changed. Refresh and try again.', 409)
        LOGGER.warning('Kubernetes request failed (HTTP %s)', error.status)
        return error_response('Could not reach the daemon control plane. Try again shortly.', 503)

    @app.get('/healthz', response_class=PlainTextResponse, include_in_schema=False)
    def health():
        return 'OK'

    @app.get('/login', include_in_schema=False)
    async def login(request: Request):
        if identity is None:
            raise HTTPException(404, 'SSO is not configured.')
        await sign_out(request)
        if managed_web and request.query_params.get('open') == 'webapp':
            request.session['open_webapp'] = True
        try:
            return await identity.authorize_redirect(request, f'{portal_url}/oidc/callback')
        except httpx.HTTPError:
            raise HTTPException(503, 'Sign-in is temporarily unavailable. Try again shortly.') from None

    @app.get('/oidc/callback', include_in_schema=False)
    async def callback(request: Request):
        if identity is None:
            raise HTTPException(404, 'SSO is not configured.')
        try:
            claims = (await identity.authorize_access_token(request)).get('userinfo') or {}
        except (OAuthError, JoseError):
            raise HTTPException(401, 'Could not verify the sign-in. Return to the portal and try again.') from None
        except httpx.HTTPError:
            raise HTTPException(503, 'Sign-in is temporarily unavailable. Try again shortly.') from None
        email = claims.get('email')
        subject = claims.get('sub')
        if (claims.get('iss') != issuer or claims.get('email_verified') is not True
                or not isinstance(email, str) or email.casefold() not in allowed
                or not isinstance(subject, str) or not subject):
            raise HTTPException(403, 'This account is not authorized to use SOS.')
        open_webapp = request.session.get('open_webapp') is True
        sign_in(request, 'oidc', subject, email.casefold())
        return RedirectResponse('/webapp/' if open_webapp else '/', status_code=303)

    @app.get('/api/auth')
    def auth_methods() -> dict[str, bool]:
        return {'password': bool(accounts), 'sso': identity is not None}

    @app.post('/api/auth/login', status_code=204, response_class=Response)
    def password_login(request: Request, form: Annotated[dict[str, str], Depends(action_form)]):
        if not accounts:
            raise HTTPException(404, 'Password sign-in is not configured.')
        if request.headers.get('origin') != portal_url:
            raise HTTPException(403, 'Sign in from the portal.')
        name = form.get('username', '').strip().casefold()
        password = form.get('password', '')
        digest = accounts.get(name)
        # Bound Argon2 memory use even if the ingress admits concurrent attempts.
        if not password_slots.acquire(blocking=False):
            raise HTTPException(503, 'Sign-in is busy. Try again shortly.')
        try:
            verified = 0 < len(password) <= 1024 and PASSWORDS.verify(digest or dummy_hash, password)
        except (InvalidHashError, VerificationError):
            verified = False
        finally:
            password_slots.release()
        if not verified or not digest:
            raise HTTPException(401, 'Incorrect username or password.')
        from_thread.run(sign_out, request)
        sign_in(request, 'password', name, name)
        return Response(status_code=204)

    def authenticated_worker(request: HTTPConnection, cookie: str | None) -> Worker:
        session = request.session
        method, account = session.get('method'), session.get('email')
        subject = session.get('subject')
        native = method == 'password' and account in accounts and subject == account
        external = method in ('oidc', None) and identity is not None and account in allowed
        if (not cookie or not (native or external) or not subject or not session.get('csrf')
                or session.get('expires_at', 0) <= time.time()
                or not sessions.valid(session.get('sid'))):
            session.clear()
            raise HTTPException(401, 'Sign in to continue.')
        return manager.worker(NATIVE_ISSUER if native else issuer, subject)

    def current_worker(request: Request, cookie: Annotated[str | None, Depends(SESSION_SCHEME)]) -> Worker:
        return authenticated_worker(request, cookie)

    @app.post('/api/auth/renew', status_code=204, response_class=Response)
    def renew_session(request: Request, _worker: Annotated[Worker, Depends(current_worker)]):
        if (request.headers.get('origin') != portal_url or not hmac.compare_digest(
                request.headers.get('x-sos-csrf', '').encode(), request.session['csrf'].encode())):
            raise HTTPException(403, 'Invalid session renewal.')
        renew(request)
        return Response(status_code=204)

    @app.get('/session.js', include_in_schema=False)
    def session_script():
        return FileResponse(FRONTEND / 'session.js', media_type='text/javascript')

    @app.get('/', include_in_schema=False)
    def index():
        return FileResponse(FRONTEND / 'index.html', media_type='text/html')

    @app.get('/connection-keys', include_in_schema=False)
    def connection_keys():
        return FileResponse(FRONTEND / 'connection-keys.html', media_type='text/html')

    @app.get('/settings/profile', include_in_schema=False)
    def profile():
        return FileResponse(FRONTEND / 'settings' / 'profile.html', media_type='text/html')

    @app.get('/logs', include_in_schema=False)
    def logs_page():
        return FileResponse(FRONTEND / 'logs.html', media_type='text/html')

    @app.get('/terminal', include_in_schema=False)
    def terminal_page():
        if not terminal_enabled:
            raise HTTPException(404, 'The terminal is not enabled.')
        # xterm creates dynamic style elements. Keep this allowance on the
        # terminal document only, without relaxing scripts or style attributes.
        html = (FRONTEND / 'terminal.html').read_text(encoding='utf-8')
        return HTMLResponse(html.replace("; style-src 'self';", "; style-src 'self'; style-src-elem 'self' 'unsafe-inline';", 1))

    @app.websocket('/api/terminal')
    async def terminal_socket(socket: WebSocket):
        if terminals is None or socket.headers.get('origin') != portal_url or socket.query_params:
            await socket.close(code=1008)
            return
        try:
            worker = authenticated_worker(socket, socket.cookies.get(SESSION_COOKIE))
        except HTTPException:
            await socket.close(code=1008)
            return
        await terminals.open(socket, worker, socket.session['sid'])

    def web_worker(connection):
        if not managed_web or connection.headers.getlist('host') != [portal_authority]:
            raise HTTPException(404, 'Web app unavailable.')
        return authenticated_worker(connection, connection.cookies.get(SESSION_COOKIE))

    if hooks:
        hooks.install(app, web_worker)

    @app.get('/webapp/', include_in_schema=False)
    def web_home(request: Request):
        try:
            worker = web_worker(request)
        except HTTPException as error:
            if error.status_code != 401:
                raise
            return RedirectResponse('/?open=webapp', status_code=303)
        renew(request)
        status = worker.web_status()
        if status != 'Ready':
            return HTMLResponse(f'<h1>Web app unavailable</h1><p>{escape(status)}</p><a href="/">Back to Overview</a>', status_code=503)
        document = (ASSETS / 'index.html').read_text(encoding='utf-8')
        binding = managed_web.binding(request.session['sid'])
        metadata = f'<meta name="sos-managed" content="{binding}" data-reconnect="1">'
        if request.session['method'] == 'password':
            metadata += (f'<meta name="sos-session" content="{request.session["csrf"]}" data-duration="{password_age}">'
                         '<script defer src="/session.js"></script>')
        return HTMLResponse(document.replace('</head>', metadata + '</head>', 1))

    @app.get('/webapp/releases/latest', include_in_schema=False)
    async def web_release(request: Request):
        web_worker(request)
        version = await managed_web.latest_version()
        return {'version': version} if version else {}

    def web_file(asset: Path, media_type: str | None = None):
        if not asset.is_file() or asset.is_symlink():
            raise HTTPException(404, 'Asset not found.')
        return FileResponse(asset, media_type=media_type)

    @app.get('/sos-video.js', include_in_schema=False)
    def video_worker(request: Request):
        web_worker(request)
        return web_file(ASSETS / 'sos-video.js', media_type='text/javascript')

    @app.get('/assets/{name}', include_in_schema=False)
    def web_asset(name: str, request: Request):
        web_worker(request)
        if not name or not all(c.isascii() and (c.isalnum() or c in '-_.') for c in name) or name in ('.', '..'):
            raise HTTPException(404, 'Asset not found.')
        return web_file(ASSETS / 'assets' / name)

    @app.websocket('/webapp/ws')
    async def web_socket(socket: WebSocket):
        # Uvicorn logs the handshake URL even with --no-access-log.
        params = socket.query_params
        socket.scope['query_string'] = b''
        rejection = 'authentication or host'
        try:
            worker = web_worker(socket)
            rejection = 'origin'
            if socket.headers.getlist('origin') != [portal_url]:
                raise ValueError
            key = socket.session['sid']
            rejection = 'tab or session binding'
            if len(params.multi_items()) != 2 or set(params) != {'client', 'view'}:
                raise ValueError
            tab = params['client']
            if str(UUID(tab)) != tab or not hmac.compare_digest(params['view'].encode(), managed_web.binding(key).encode()):
                raise ValueError
            rejection = 'reconnect protocol'
            protocols = socket.scope['subprotocols']
            page, attempt = None, 0
            if protocols:
                protocol, = protocols
                match = re.fullmatch(r'sos\.web\.([0-9a-f-]{36})\.([1-9][0-9]{0,9})', protocol)
                if not match or str(UUID(match[1])) != match[1]:
                    raise ValueError
                page, attempt = match[1], int(match[2])
        except (HTTPException, ValueError):
            LOGGER.warning('Managed WebSocket rejected: %s', rejection)
            await socket.close(code=1008)
            return
        await managed_web.open(socket, key, tab, worker, page, attempt)

    @app.get('/api/daemon', response_model=Dashboard,
             responses={401: {'model': ErrorResponse}, 503: {'model': ErrorResponse}})
    def dashboard(request: Request, worker: Annotated[Worker, Depends(current_worker)]):
        if request.headers.get('x-sos-poll') != '1':
            renew(request)
        worker.ensure()
        return {'account': request.session['email'], 'csrf': request.session['csrf'],
                'session_duration': password_age if request.session['method'] == 'password' else None,
                'endpoint': worker.endpoint, 'worker_name': worker.name, **worker.details(),
                'tokens': worker.tokens(), 'terminal_enabled': terminal_enabled, 'webapp_enabled': managed_web is not None}

    @app.get('/api/daemon/logs', response_model=list[LogEntry],
             responses={code: {'model': ErrorResponse} for code in (400, 401, 409, 503)})
    def logs(request: Request, worker: Annotated[Worker, Depends(current_worker)],
             source: Literal['current', 'previous'] = 'current'):
        if set(request.query_params) - {'source'} or len(request.query_params.getlist('source')) > 1:
            raise HTTPException(400, 'Only one log source is allowed.')
        return worker.logs(previous=source == 'previous')

    @app.post('/api/mobile/{action}')
    def mobile(action: Literal['connect', 'revoke'], request: Request,
               form: Annotated[dict[str, str], Depends(action_form)]):
        # Device authentication never establishes a dashboard session or accepts
        # a target worker from the caller. Only local password accounts can pair.
        headers = request.headers.getlist('authorization')
        account = form.get('username', '')
        if request.query_params or set(form) != {'username'}:
            raise HTTPException(400, 'Expected only a username.')
        if len(headers) != 1 or not re.fullmatch(r'Bearer sosm_[0-9a-f]{64}', headers[0]) or account not in accounts:
            raise HTTPException(401, 'Sign in again to connect this device.')
        worker = manager.worker(NATIVE_ISSUER, account)
        device_key = headers[0].removeprefix('Bearer ')
        try:
            if action == 'revoke':
                worker.mobile_revoke(device_key)
                return Response(status_code=204)
            return worker.mobile_connect(device_key)
        except ApiException as error:
            if error.status in (401, 404):
                raise HTTPException(401, 'Sign in again to connect this device.') from None
            raise

    @app.post('/actions/{action}', status_code=204, response_class=Response,
              responses={201: {'model': IssuedToken, 'description': 'Token created. Copy it now.'},
                         **{code: {'model': ErrorResponse} for code in (400, 401, 403, 409, 413, 415, 503)}},
              openapi_extra={'requestBody': {'required': True, 'content': {'application/x-www-form-urlencoded': {
                  'schema': {'type': 'object', 'required': ['csrf'], 'properties': {
                      'csrf': {'type': 'string', 'description': 'Value from GET /api/daemon'},
                       'name': {'type': 'string', 'maxLength': 64, 'description': 'Required for issue'},
                       'mobile': {'type': 'string', 'enum': ['1'], 'description': 'Pair a device with a renewable 30-day key'},
                      'expires_in': {'type': 'string', 'enum': ['7', '30', '90', 'never'], 'default': 'never'},
                      'token_id': {'type': 'string', 'description': 'Token ID for revoke'},
                      'image': {'type': 'string', 'description': 'Allowed image for change-image'},
                      'confirmation': {'type': 'string', 'description': 'Must be DELETE for delete-volume'},
                  }}}}}})
    def update(action: Literal['start-vm', 'stop-vm', 'start', 'stop', 'restart', 'change-image', 'delete-volume', 'issue', 'revoke', 'logout'], request: Request,
               worker: Annotated[Worker, Depends(current_worker)], form: Annotated[dict[str, str], Depends(action_form)]):
        if not hmac.compare_digest(form.get('csrf', '').encode(), request.session['csrf'].encode()):
            raise HTTPException(403, 'Invalid CSRF token. Refresh the portal and try again.')
        if action == 'logout':
            from_thread.run(sign_out, request)
            return Response(status_code=204)
        renew(request)
        if action in ('start-vm', 'stop-vm'):
            worker.power_vm(action == 'start-vm')
        elif action in ('start', 'stop'):
            worker.scale(action == 'start')
        elif action == 'restart':
            worker.restart()
        elif action == 'change-image':
            worker.change_image(form.get('image', ''))
        elif action == 'delete-volume':
            if form.get('confirmation') != 'DELETE':
                raise HTTPException(400, 'Confirm permanent deletion of the VM disk.')
            worker.delete_volume()
        elif action == 'issue':
            name = form.get('name', '').strip()
            if not 1 <= len(name) <= 64 or not name.isprintable():
                raise HTTPException(400, 'Enter a printable token name between 1 and 64 characters.')
            duration = form.get('expires_in', 'never')
            if duration not in ('7', '30', '90', 'never'):
                raise HTTPException(400, 'Choose a supported token lifetime.')
            try:
                if 'mobile' in form:
                    if request.session.get('method') != 'password' or form['mobile'] != '1' or duration != '30':
                        raise HTTPException(400, 'Mobile pairing requires password sign-in and a 30-day key.')
                    return JSONResponse(worker.pair_mobile(name), status_code=201)
                return JSONResponse({'token': worker.issue(name, None if duration == 'never' else int(duration))}, status_code=201)
            except ApiException as error:
                if error.reason == 'Token limit reached':
                    raise HTTPException(409, 'Token limit reached. Revoke an unused token first.') from None
                raise
        elif action == 'revoke':
            worker.revoke(form.get('token_id', ''))
        return Response(status_code=204)

    return app
