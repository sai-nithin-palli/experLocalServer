#!/bin/sh
# ==============================================================================
# BCAS Application Startup Script (Ubuntu / Debian)
# ==============================================================================
#
# Purpose:
#   Starts the BCAS application JAR directly.
#   Intended to be called by a @reboot cron job so the application
#   automatically restarts after a system reboot.
#
# Target OS:
#   Ubuntu / Debian and derivatives
#
# Usage:
#   Manual:   sudo sh /opt/BCAS/BCASDeploy/bcas_start.sh
#   Via cron:  @reboot /bin/sh /opt/BCAS/BCASDeploy/bcas_start.sh
#
# ==============================================================================

DEPLOY_DIR="/opt/BCAS/BCASDeploy"
LOG_FILE="/opt/BCAS/BCASDeploy/bcas_autostart.log"
MAX_PG_WAIT=120   # seconds to wait for PostgreSQL before giving up

# ----------------------------------------------------------
# Logging helper
# ----------------------------------------------------------
log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $1" >> "$LOG_FILE"
}

log "======================================================"
log "BCAS Auto-Start triggered (system boot / manual run)"
log "======================================================"

# ----------------------------------------------------------
# 1. Source .bashrc to pick up JAVA_HOME and PATH
# ----------------------------------------------------------
# Determine which user's .bashrc to source
if [ -n "$SUDO_USER" ]; then
    TARGET_USER="$SUDO_USER"
else
    TARGET_USER="root"
fi
TARGET_HOME=$(getent passwd "$TARGET_USER" 2>/dev/null | cut -d: -f6)
TARGET_BASHRC="$TARGET_HOME/.bashrc"

if [ -f "$TARGET_BASHRC" ]; then
    log "Sourcing $TARGET_BASHRC for JAVA_HOME..."
    # Source in a way that tolerates interactive-only settings
    set +e
    . "$TARGET_BASHRC" 2>/dev/null
    set -e
fi

# Fallback: if JAVA_HOME is still not set, try the known BCAS path
if [ -z "$JAVA_HOME" ] || [ ! -d "$JAVA_HOME" ]; then
    if [ -d "/opt/BCAS/BCASSoftwaresDownloads/java" ]; then
        export JAVA_HOME="/opt/BCAS/BCASSoftwaresDownloads/java"
        export PATH="$JAVA_HOME/bin:$PATH"
        log "JAVA_HOME set via fallback: $JAVA_HOME"
    else
        log "ERROR: JAVA_HOME could not be resolved. Aborting."
        exit 1
    fi
fi

log "JAVA_HOME = $JAVA_HOME"
log "java -version: $(java -version 2>&1 | head -n 1)"

# ----------------------------------------------------------
# 2. Wait for PostgreSQL to become ready
# ----------------------------------------------------------
log "Waiting for PostgreSQL to become ready (max ${MAX_PG_WAIT}s)..."
WAITED=0
while [ $WAITED -lt $MAX_PG_WAIT ]; do
    if pg_isready -q 2>/dev/null; then
        log "PostgreSQL is ready (waited ${WAITED}s)."
        break
    fi
    sleep 2
    WAITED=$((WAITED + 2))
done

if [ $WAITED -ge $MAX_PG_WAIT ]; then
    log "WARNING: PostgreSQL did not become ready within ${MAX_PG_WAIT}s. Attempting to start anyway..."
fi

# ----------------------------------------------------------
# 3. Check if the application is already running
# ----------------------------------------------------------
if pgrep -f "bcas.jar" > /dev/null 2>&1; then
    log "BCAS application is already running (PID: $(pgrep -f 'bcas.jar')). Skipping start."
    exit 0
fi

# ----------------------------------------------------------
# 4. Start the BCAS application JAR
# ----------------------------------------------------------
if [ ! -f "$DEPLOY_DIR/bcas.jar" ]; then
    log "ERROR: bcas.jar not found at $DEPLOY_DIR/bcas.jar"
    exit 1
fi

if [ ! -f "$DEPLOY_DIR/application.properties" ]; then
    log "ERROR: application.properties not found at $DEPLOY_DIR/application.properties"
    exit 1
fi

JVMARGS="-Xms512M -Xmx10G"

log "Starting BCAS application..."
log "Command: java $JVMARGS -jar bcas.jar --spring.config.location=application.properties"
cd "$DEPLOY_DIR"
nohup java $JVMARGS -jar bcas.jar --spring.config.location=application.properties >> "$LOG_FILE" 2>&1 &
JAR_PID=$!

# Give it a moment to start
sleep 5

# Verify the JAR process is running
if pgrep -f "bcas.jar" > /dev/null 2>&1; then
    log "BCAS application started successfully (PID: $(pgrep -f 'bcas.jar'))."
else
    log "WARNING: bcas.jar process not detected after startup. Check log for errors."
fi

log "======================================================"
log "BCAS Auto-Start script completed."
log "======================================================"

exit 0
