#!/usr/bin/env fish
# MTN-HEADLESS-XVFB-001: run the phantom 1.21.1 client headless under Xvfb.
#
# Host is Wayland: we force GLFW down the X11 path by clearing WAYLAND_DISPLAY
# and setting XDG_SESSION_TYPE=x11, then run inside a private Xvfb display so no
# Minecraft window ever appears on the user's real session (DISPLAY=:0 stays clean;
# xvfb-run -a allocates a private DISPLAY for the child).
#
# Hardware GL: this host's NVIDIA RTX 3060 exposes GL 4.6 with direct rendering
# under Xvfb (verified with `glxinfo -B`), so we do NOT force software rendering.
# LIBGL_ALWAYS_SOFTWARE=1 is a FALLBACK ONLY, and only if GL context creation or
# the LWJGL window fails under a given driver/host - do not set it by default.
#
# Audio: ALSOFT_DRIVERS=null forces OpenAL-soft's null backend so headless runs are
# silent on the host (no real output device opened). The 1.21.1 Sound engine still
# starts (OpenAL initialized on device Null) and selftest stays 23/23 PASS.
#
# Usage (from the repo root; any ./gradlew runClient argument is forwarded):
#   scripts/run-headless.sh -Dphantom.runtimeOnly=true ... flags ...
#
set -l script_dir (dirname (realpath (status --current-filename)))
cd "$script_dir/.."

xvfb-run -a -s "-screen 0 1280x720x24 +extension GLX +extension RANDR" \
  env WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null \
  ./gradlew runClient $argv
