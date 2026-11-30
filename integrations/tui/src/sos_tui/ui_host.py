"""Optional presentation-host veto before a widget enters a backend action state."""


def backend_action_allowed(app) -> bool:
    """Standalone widgets and the normal terminal app keep their existing behavior."""
    allow = getattr(app, "allow_backend_action", None)
    return allow is None or allow()
