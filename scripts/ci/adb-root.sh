#!/usr/bin/env bash
# SPDX-License-Identifier: Unlicense

ADB_ROOT_ATTEMPTS=3
ADB_ROOT_COMMAND_S=30
ADB_ROOT_ID_S=15

# `root` may lose its connection while adbd restarts. Reconnect on every
# attempt; only a successful UID query proves that the rooted daemon is ready.
require_root_adb() {
    local attempt uid
    for attempt in $(seq 1 "$ADB_ROOT_ATTEMPTS"); do
        timeout "$ADB_ROOT_COMMAND_S" "$ADB" wait-for-device || continue
        timeout "$ADB_ROOT_COMMAND_S" "$ADB" root || true
        sleep 2
        timeout "$ADB_ROOT_COMMAND_S" "$ADB" wait-for-device || continue
        if uid="$(timeout "$ADB_ROOT_ID_S" "$ADB" shell id -u)" \
            && [ "$(printf '%s' "$uid" | tr -d '\r')" = "0" ]; then
            return
        fi
    done
    fail "adbd is not root after $ADB_ROOT_ATTEMPTS connection attempts"
}
