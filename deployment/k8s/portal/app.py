import hmac
import os
import secrets
from urllib.parse import urlsplit

from authlib.integrations.flask_client import OAuth, OAuthError
from flask import Flask, abort, redirect, render_template, request, session, url_for
from kubernetes.client.exceptions import ApiException

from workloads import Workloads


def create_app(settings=None, workloads=None):
    settings = os.environ if settings is None else settings
    portal_url = settings['PORTAL_URL'].rstrip('/')
    issuer = settings['OIDC_ISSUER'].rstrip('/')
    for value in (portal_url, issuer):
        url = urlsplit(value)
        if url.scheme != 'https' or not url.hostname or url.username or url.query or url.fragment:
            raise ValueError('Public portal and OIDC issuer URLs must use HTTPS')
    allowed = frozenset(email.strip().casefold() for email in settings['ALLOWED_EMAILS'].split(',') if email.strip())
    if not allowed or len(settings['SESSION_KEY']) < 32:
        raise ValueError('Configure allowed accounts and a session key of at least 32 characters')

    app = Flask(__name__)
    app.config.update(SECRET_KEY=settings['SESSION_KEY'], SESSION_COOKIE_NAME='__Host-sos',
                      SESSION_COOKIE_SECURE=True, SESSION_COOKIE_HTTPONLY=True,
                      SESSION_COOKIE_SAMESITE='Lax', PERMANENT_SESSION_LIFETIME=3600,
                      SESSION_REFRESH_EACH_REQUEST=False, MAX_CONTENT_LENGTH=4096,
                      TRUSTED_HOSTS=[urlsplit(portal_url).hostname])
    manager = workloads if workloads is not None else Workloads.in_cluster(settings)
    oauth = OAuth(app)
    identity = oauth.register('identity', client_id=settings['OIDC_CLIENT_ID'],
                              client_secret=settings['OIDC_CLIENT_SECRET'],
                              server_metadata_url=f'{issuer}/.well-known/openid-configuration',
                              client_kwargs={'scope': 'openid email', 'code_challenge_method': 'S256', 'default_timeout': 10})

    @app.after_request
    def protect(response):
        response.headers.update({'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer',
                                 'X-Content-Type-Options': 'nosniff',
                                 'Content-Security-Policy': "default-src 'none'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"})
        return response

    @app.errorhandler(ApiException)
    def kube_error(error):
        app.logger.warning('Kubernetes request failed (HTTP %s)', error.status)
        return 'Could not update the daemon. Try again shortly.', 503

    @app.get('/healthz')
    def health():
        return 'OK'

    @app.get('/login')
    def login():
        session.clear()
        return identity.authorize_redirect(f'{portal_url}/oidc/callback')

    @app.get('/oidc/callback')
    def callback():
        try:
            claims = identity.authorize_access_token().get('userinfo') or {}
        except OAuthError:
            abort(401, 'Could not verify the sign-in. Return to the portal and try again.')
        email = claims.get('email')
        subject = claims.get('sub')
        if (claims.get('iss') != issuer or claims.get('email_verified') is not True
                or not isinstance(email, str) or email.casefold() not in allowed
                or not isinstance(subject, str) or not subject):
            abort(403, 'This account is not authorized to use SOS.')
        session.clear()
        session.permanent = True
        session.update(subject=subject, email=email.casefold(), csrf=secrets.token_urlsafe(32))
        return redirect(url_for('index'), code=303)

    def current_worker():
        if session.get('email') not in allowed or not session.get('subject'):
            abort(401)
        return manager.worker(issuer, session['subject'])

    def dashboard(worker, token=None):
        return render_template('index.html', account=session['email'], csrf=session['csrf'],
                               endpoint=worker.endpoint, status=worker.status(),
                               tokens=worker.tokens(), token=token)

    @app.get('/')
    def index():
        if session.get('email') not in allowed or not session.get('subject'):
            return render_template('index.html', account=None)
        worker = current_worker()
        worker.ensure()
        return dashboard(worker)

    @app.post('/actions/<action>')
    def update(action):
        worker = current_worker()
        if not hmac.compare_digest(request.form.get('csrf', '').encode(), session['csrf'].encode()):
            abort(403)
        if action == 'logout':
            session.clear()
        elif action in ('start', 'stop'):
            worker.scale(action == 'start')
        elif action == 'issue':
            name = request.form.get('name', '').strip()
            if not 1 <= len(name) <= 64 or not name.isprintable():
                abort(400, 'Enter a token name between 1 and 64 characters.')
            return dashboard(worker, worker.issue(name))
        elif action == 'revoke':
            worker.revoke(request.form.get('token_id', ''))
        else:
            abort(404)
        return redirect(url_for('index'), code=303)

    return app
