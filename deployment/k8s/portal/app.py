import hmac
import json
import logging
import os
from pathlib import Path
import secrets
import ssl
from threading import BoundedSemaphore
import time
from typing import Annotated, Literal
from urllib.parse import parse_qs, urlsplit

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

from terminal import TerminalSessions
from workloads import Worker, WorkerError, Workloads


LOGGER = logging.getLogger(__name__)
FRONTEND = Path(__file__).resolve().parent / 'frontend' / 'build'
SESSION_COOKIE = '__Host-sos'
SESSION_AGE = 3600
FORM_LIMIT = 4096
SESSION_SCHEME = APIKeyCookie(name=SESSION_COOKIE, scheme_name='PortalSession', auto_error=False)
PASSWORDS = PasswordHasher(time_cost=2, memory_cost=19456, parallelism=1)
NATIVE_ISSUER = 'urn:sos:local-account'


class TokenLabel(BaseModel):
    id: str
    name: str
    prefix: str | None
    expires_at: int | None


class Dashboard(BaseModel):
    account: str
    csrf: str
    endpoint: str
    worker_name: str
    memory_limit: str | None
    memory_used: str | None
    disk_capacity: str | None
    status: Literal['Stopped', 'Stopping', 'Starting', 'Ready', 'Error']
    tokens: list[TokenLabel]
    image: str
    images: list[str]
    volume: Literal['Present', 'Deleting', 'Missing']
    reset_pending: bool
    terminal_enabled: bool


class IssuedToken(BaseModel):
    token: str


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

    app = FastAPI(title='SOS Portal API', docs_url=None, redoc_url=None, redirect_slashes=False)
    app.add_middleware(SessionMiddleware, secret_key=settings['SESSION_KEY'], session_cookie=SESSION_COOKIE,
                       max_age=SESSION_AGE, https_only=True, same_site='lax')
    app.mount('/_app', StaticFiles(directory=FRONTEND / '_app', check_dir=False), name='assets')
    app.mount('/brand', StaticFiles(directory=FRONTEND / 'brand', check_dir=False), name='brand')
    manager = workloads if workloads is not None else Workloads.in_cluster(settings)
    terminal_enabled = settings.get('TERMINAL_ENABLED') == 'true'
    terminals = TerminalSessions() if terminal_enabled else None
    identity = None
    if issuer:
        ca_bundle = settings.get('REQUESTS_CA_BUNDLE')
        verify = ssl.create_default_context(cafile=ca_bundle) if ca_bundle else True
        identity = OAuth().register('identity', client_id=settings['OIDC_CLIENT_ID'],
                                    client_secret=settings['OIDC_CLIENT_SECRET'],
                                    server_metadata_url=f'{issuer}/.well-known/openid-configuration',
                                    client_kwargs={'scope': 'openid email', 'code_challenge_method': 'S256',
                                                   'timeout': 10, 'verify': verify})

    def sign_in(request, method, subject, account):
        request.session.clear()
        request.session.update(method=method, subject=subject, email=account, csrf=secrets.token_urlsafe(32),
                               expires_at=int(time.time()) + SESSION_AGE)

    @app.middleware('http')
    async def protect(request, call_next):
        response = await call_next(request)
        # The prerendered page carries SvelteKit's script hashes in its CSP meta tag.
        policy = "frame-ancestors 'none'"
        if request.url.path not in ('/', '/connection-keys', '/settings/profile', '/terminal') or response.status_code != 200:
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
        request.session.clear()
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
        sign_in(request, 'oidc', subject, email.casefold())
        return RedirectResponse('/', status_code=303)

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
        sign_in(request, 'password', name, name)
        return Response(status_code=204)

    def authenticated_worker(request: HTTPConnection, cookie: str | None) -> Worker:
        session = request.session
        method, account = session.get('method'), session.get('email')
        subject = session.get('subject')
        native = method == 'password' and account in accounts and subject == account
        external = method in ('oidc', None) and identity is not None and account in allowed
        if (not cookie or not (native or external) or not subject or not session.get('csrf')
                or session.get('expires_at', 0) <= time.time()):
            session.clear()
            raise HTTPException(401, 'Sign in to continue.')
        return manager.worker(NATIVE_ISSUER if native else issuer, subject)

    def current_worker(request: Request, cookie: Annotated[str | None, Depends(SESSION_SCHEME)]) -> Worker:
        return authenticated_worker(request, cookie)

    @app.get('/', include_in_schema=False)
    def index():
        return FileResponse(FRONTEND / 'index.html', media_type='text/html')

    @app.get('/connection-keys', include_in_schema=False)
    def connection_keys():
        return FileResponse(FRONTEND / 'connection-keys.html', media_type='text/html')

    @app.get('/settings/profile', include_in_schema=False)
    def profile():
        return FileResponse(FRONTEND / 'settings' / 'profile.html', media_type='text/html')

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
        await terminals.open(socket, worker, socket.session['expires_at'])

    @app.get('/api/daemon', response_model=Dashboard,
             responses={401: {'model': ErrorResponse}, 503: {'model': ErrorResponse}})
    def dashboard(request: Request, worker: Annotated[Worker, Depends(current_worker)]):
        worker.ensure()
        return {'account': request.session['email'], 'csrf': request.session['csrf'],
                'endpoint': worker.endpoint, 'worker_name': worker.name, **worker.details(),
                'tokens': worker.tokens(), 'terminal_enabled': terminal_enabled}

    @app.post('/actions/{action}', status_code=204, response_class=Response,
              responses={201: {'model': IssuedToken, 'description': 'Token created. Copy it now.'},
                         **{code: {'model': ErrorResponse} for code in (400, 401, 403, 409, 413, 415, 503)}},
              openapi_extra={'requestBody': {'required': True, 'content': {'application/x-www-form-urlencoded': {
                  'schema': {'type': 'object', 'required': ['csrf'], 'properties': {
                      'csrf': {'type': 'string', 'description': 'Value from GET /api/daemon'},
                      'name': {'type': 'string', 'maxLength': 64, 'description': 'Required for issue'},
                      'expires_in': {'type': 'string', 'enum': ['7', '30', '90', 'never'], 'default': 'never'},
                      'token_id': {'type': 'string', 'description': 'Token ID for revoke'},
                      'image': {'type': 'string', 'description': 'Allowed image for change-image'},
                      'confirmation': {'type': 'string', 'description': 'Must be DELETE for delete-volume'},
                  }}}}}})
    def update(action: Literal['start', 'stop', 'restart', 'change-image', 'delete-volume', 'issue', 'revoke', 'logout'], request: Request,
               worker: Annotated[Worker, Depends(current_worker)], form: Annotated[dict[str, str], Depends(action_form)]):
        if not hmac.compare_digest(form.get('csrf', '').encode(), request.session['csrf'].encode()):
            raise HTTPException(403, 'Invalid CSRF token. Refresh the portal and try again.')
        if action == 'logout':
            request.session.clear()
        elif action in ('start', 'stop'):
            worker.scale(action == 'start')
        elif action == 'restart':
            worker.restart()
        elif action == 'change-image':
            worker.change_image(form.get('image', ''))
        elif action == 'delete-volume':
            if form.get('confirmation') != 'DELETE':
                raise HTTPException(400, 'Confirm permanent deletion of the daemon volume.')
            worker.delete_volume()
        elif action == 'issue':
            name = form.get('name', '').strip()
            if not 1 <= len(name) <= 64 or not name.isprintable():
                raise HTTPException(400, 'Enter a printable token name between 1 and 64 characters.')
            duration = form.get('expires_in', 'never')
            if duration not in ('7', '30', '90', 'never'):
                raise HTTPException(400, 'Choose a supported token lifetime.')
            try:
                return JSONResponse(IssuedToken(token=worker.issue(name, None if duration == 'never' else int(duration))).model_dump(), status_code=201)
            except ApiException as error:
                if error.reason == 'Token limit reached':
                    raise HTTPException(409, 'Token limit reached. Revoke an unused token first.') from None
                raise
        elif action == 'revoke':
            worker.revoke(form.get('token_id', ''))
        return Response(status_code=204)

    return app
