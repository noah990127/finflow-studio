"""Nexus studio Python worker."""
from ._desktop_boundary import enforce as _enforce

# The separately installed desktop browser shares this package with server images.
# It can coexist with an employee CLI on PATH, but never on a server.
import os as _os
if "DATABUDDY_SERVER" in _os.environ:
    _enforce()

