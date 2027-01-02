# Crewmate webhooks

Use one public URL per Crewmate, not per dive. Start with **inbound only**.
The [managed portal](../deployment/k8s/WEBHOOKS.md) authenticates Slack or
signed JSON, filters senders and destinations, and dispatches to a running worker.
Only the portal accepts public traffic. Do not expose `sosd`, an MCP server or
an Integration Key. This is separate from the saved-task `crewmate.trigger` command.

The Crewmate may skip an event, start a dive or continue the matching dive.
A Slack thread is identified by team, channel and root message timestamp, within
one account, Crewmate and source. A valid event is untrusted data, not a human
message, approval or validation. See [delivery semantics](daemon-protocol.md#portal-webhooks).
Messages can reach the model and be retained in history. Test in an isolated
workspace using a dedicated Crewmate and non-sensitive data. Authorizing an
external reply lets model-generated text leave that workspace without human
review. It does **not** prevent the model from including sensitive information.

## Worker policy

Use the actual worker name (`u-…`), stable Crewmate ID from `crewmate.list`,
source name and exact sender IDs from the portal setup. Generate a unique random
32-byte worker key in a secret manager, encoded as 64 lowercase hex characters.
Use that exact ASCII string for the portal's `workerKey` and the worker's `key`.
Do not reuse a Slack signing secret, OAuth token, source secret or another account's key.

Run the following examples **yourself** in a private, unrecorded terminal in the
worker guest, as the daemon user, not in chat or an agent shell. Use a protected
home directory. Do not put credentials in the repository, URLs, arguments,
public `env`, logs, shell history or conversation history. The samples read
secrets from a masked terminal and stop if masking is unavailable.

Create `$XDG_DATA_HOME/sos/webhooks.json` (default `~/.local/share/sos/webhooks.json`)
as a regular file owned by the daemon user, mode `0600`, at most 64 KiB. This
example creates a **new** policy matching the [portal example](../deployment/k8s/WEBHOOKS.md#setup).
Replace the sample IDs first. Omit unused sources; use exactly one entry per
`(crewmateId, source)` with a nonempty sender list.

```sh
python3 -I - <<'PY'
import getpass, json, os, re, warnings
from pathlib import Path
warnings.simplefilter('error', getpass.GetPassWarning)
base = Path(os.getenv('XDG_DATA_HOME', ''))
path = (base if base.is_absolute() else Path.home()/'.local/share')/'sos/webhooks.json'
path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
key = getpass.getpass('Worker key: ')
if not re.fullmatch('[a-f0-9]{64}', key): raise SystemExit('Invalid key format')
policy = {'account': 'u-replace', 'key': key, 'sources': [
    {'crewmateId': 'review', 'source': 'support', 'senders': ['U1']},
    {'crewmateId': 'review', 'source': 'builds', 'senders': ['ci']},
]}
with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), 'w') as f:
    json.dump(policy, f, indent=2)
PY
```

The daemon checks the signature over the exact UTF-8 bytes **before** parsing
and requires the portal dispatch timestamp within five minutes. Synchronize clocks.
Even a correctly signed event must match the private account, Crewmate, source and
sender. No callback is configured by default. To change the policy, publish the
complete replacement atomically with the same ownership and mode, for example
using a secret manager. A changed file invalidates outstanding reply grants.

## Optional Slack replies

1. Follow the [Slack test setup](../deployment/k8s/WEBHOOKS.md#slack-test).
   Use a dedicated bot, `app_mentions:read` and `chat:write`, invited to one test
   channel. Test mentions, not a channel-wide message subscription. A free workspace
   needs an available app slot and installation permission. Hosting and model usage
   are separate. No Slack Workflow Builder or browser session token is required.
2. Install a reviewed, pinned release of [korotovsky/slack-mcp-server](https://github.com/korotovsky/slack-mcp-server)
   supporting bot tokens and stdio on the daemon host. Use a trusted absolute
   executable path outside the workspace. A local MCP process is **not sandboxed**.
   Verify the version's tool schema and bot scope requirements before enabling it.
3. Add this public entry to `$XDG_CONFIG_HOME/sos/mcps.json` (default
   `~/.config/sos/mcps.json`). Substitute the installed path and real channel ID.
   A workspace entry overrides a global namesake. Do not set `SLACK_MCP_ENABLED_TOOLS`
   to enable posting: that can bypass the server's channel restriction.

```json
{
  "mcpServers": {
    "slack-test": {
      "command": "/opt/slack-mcp-server",
      "args": ["--transport", "stdio"],
      "env": {"SLACK_MCP_ADD_MESSAGE_TOOL": "C1"}
    }
  }
}
```

4. In the same launch workspace, review the exact configuration via `/mcps` →
   Connect. Approve only that configuration. An initial connection can fail
   without the bot token. The stdio secret environment is a [daemon API](daemon-protocol.md#mcp-management),
   not a bearer-token field. This helper targets the managed guest's private Unix
   socket, verifies the reviewed executable and options, and **replaces the full
   secret environment** for this dedicated server. Adjust the path and channel
   here to match. It prints only the nonsecret identity, not credentials.

```sh
python3 -I - <<'PY'
import getpass, json, socket, uuid, warnings
from pathlib import Path
warnings.simplefilter('error', getpass.GetPassWarning)
s = socket.socket(socket.AF_UNIX)
s.settimeout(30)
s.connect(str(Path.home()/'.sosd.sock'))
f = s.makefile('rb')
if json.loads(f.readline()).get('type') != 'daemon.ready': raise SystemExit('Daemon not ready')
def call(command, **fields):
    rid = str(uuid.uuid4())
    s.sendall((json.dumps(dict(type=command, requestId=rid, **fields))+'\n').encode())
    while True:
        msg = json.loads(f.readline())
        if msg.get('requestId') == rid:
            if msg['type'] == 'request.failed': raise SystemExit('Request failed')
            return msg
call('integration.configure', workspace='/data/workspace', kind='tui')
server = next(x for x in call('mcp.list')['servers'] if x['name'] == 'slack-test')
cfg = server['config']
if (not server['trusted'] or server['scope'] != 'global' or cfg.get('type') != 'stdio'
    or cfg['command'] != '/opt/slack-mcp-server' or cfg['args'] != ['--transport', 'stdio']
    or cfg['env'] != {'SLACK_MCP_ADD_MESSAGE_TOOL': 'C1'} or cfg['cwd']):
    raise SystemExit('Check MCP configuration and approval')
token = getpass.getpass('Slack bot token: ')
if not token.startswith('xoxb-'): raise SystemExit('Expected bot token')
call('mcp.secrets', name=server['name'], identity=server['identity'],
     environment={'SLACK_MCP_XOXB_TOKEN': token})
print('MCP identity:', server['identity'])
s.sendall(b'{"type":"integration.close"}\n')
s.close()
PY
```

5. In `/mcps`, ensure the approved server is **connected and enabled**. Connect
   again if necessary. The bot token stays in `$XDG_DATA_HOME/sos/mcps/auth.json`
   (`0600`). Do not put it in `webhooks.json`. The webhook never connects a server.
6. Add this `reply` object **only to the `support` source** in the worker policy,
   substituting the identity from `mcp.list`, team ID and channel ID. Review the
   exact tool and mapping as a standing authorization to post public text.

```json
{
  "server": "slack-test",
  "identity": "replace-with-the-64-character-identity",
  "tool": "conversations_add_message",
  "scope": ["T1", "C1"],
  "arguments": {
    "channel_id": "$1",
    "thread_ts": "$2",
    "payload": "$text",
    "content_type": "text/plain"
  }
}
```

The daemon accepts an ordered `conversation` of 1–8 opaque IDs, each matching
`[A-Za-z0-9_.-]{1,128}`. The portal validates provider-specific formats such as
Slack timestamps. `scope` must equal the entire tuple except the last ID. Only
this team and channel get replies. Other allowed channels remain inbound-only.

In the flat string argument map, `$0` through `$7` select existing signed
conversation components by index. The last ID and its immediate parent (if any)
must both be mapped. For Slack, `$1` and `$2` are required; `$0` is optional.
For the portal's generic JSON source use `scope: []` and bind `$0` to its sole
conversation ID, restricted by the portal's allowlist. Each placeholder is a
whole value, used at most once. `$text` is required and is the only model-controlled
value. Other strings are constants. Never bind `$text` to a destination, command,
URL or executable template.

Only the destination dive can use `dive_reply({text})`. It cannot choose a
server, tool, destination or additional arguments. The daemon freezes the live
tool definition for the turn and rechecks the private policy, configuration
identity, approval, connection, enablement and tool binding on use. Identity pins
configuration, not executable bytes. No other MCP permissions change. A successful
MCP response is not proof of Slack delivery. Failure, timeout and cancellation can
leave the outcome unknown; the attempt cannot be repeated. No automatic forwarding
of final answers or publication during history replay.

## Verify and revoke

Mention the bot from the allowed user in the test channel, asking for a short
public reply. Check the Logbook, the destination dive and the original Slack
thread. Mention it again in that thread and check continuity for an eligible dive.
Use a new top-level mention to test isolation. Try a disallowed sender, and then
disable the MCP server and verify a new accepted event cannot post. Remove `reply`
to revoke publication, or remove the source on **both** sides to stop delivery.
Disable or disconnect the server in `/mcps` and revoke the bot token in Slack when
finished. Changes cannot recall an already dispatched message.

Offline checks (after building `daemon-session-tests`) use a fake MCP peer and
isolated XDG directories, not a Slack account:

```sh
ctest --test-dir build-ai --output-on-failure -R 'WebhookTest|McpManagerTest'
```
