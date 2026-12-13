#!/bin/sh
# ==============================================================================
# BCAS Application Startup Script (RHEL / CentOS / Rocky / Alma)
# ==============================================================================
#
# Purpose:
#   Starts the BCAS application JAR directly.
#   Intended to be called by a @reboot cron job so the application
#   automatically restarts after a system reboot.
#
# Target OS:
#   RHEL, CentOS, Rocky Linux, AlmaLinux and derivatives
#
# Usage:
#   Manual:   sudo sh /opt/BCAS/BCASDeploy/bcas_start_rhel.sh
#   Via cron:  @reboot /bin/sh /opt/BCAS/BCASDeploy/bcas_start_rhel.sh
#
# ==============================================================================

DEPLOY_DIR="/opt/BCAS/BCASDeploy"
LOG_FILE="/opt/BCAS/BCASDeploy/bcas_autostart.log"
MAX_PG_WAIT=120   # seconds to wait for PostgreSQL before giving up

# ----------------------------------------------------------
# 0. Augment PATH for RHEL PostgreSQL installations
# ----------------------------------------------------------
# RHEL installs PostgreSQL to /usr/pgsql-<version>/bin/ which is NOT
# on the default cron PATH (/usr/bin:/bin). We scan for all installed
# versions and prepend them so pg_isready can be found.
for pg_dir in /usr/pgsql-*/bin; do
    if [ -d "$pg_dir" ]; then
        PATH="$pg_dir:$PATH"
    fi
done
# getenforce lives in /usr/sbin, which is also not on cron's PATH
PATH="$PATH:/usr/sbin:/sbin"
export PATH

# ----------------------------------------------------------
# Logging helper
# ----------------------------------------------------------
log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $1" >> "$LOG_FILE"
}

log "======================================================"
log "BCAS Auto-Start triggered (system boot / manual run)"
log "OS: $(cat /etc/redhat-release 2>/dev/null || echo 'unknown')"
log "======================================================"

# ----------------------------------------------------------
# SELinux context logging
# ----------------------------------------------------------
# RHEL has SELinux in ENFORCING mode by default.
# If the JAR fails to start silently, SELinux denial is a common cause.
if command -v getenforce >/dev/null 2>&1; then
    SELINUX_MODE=$(getenforce)
    log "SELinux mode: $SELINUX_MODE"
    if [ "$SELINUX_MODE" = "Enforcing" ]; then
        log "NOTE: SELinux is enforcing. If the app fails silently, check:"
        log "      sudo ausearch -m avc -ts recent"
    fi
fi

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

# Also try /etc/profile.d/ scripts (common on RHEL for Java SDK setup)
if [ -d "/etc/profile.d" ]; then
    for profile_script in /etc/profile.d/java*.sh /etc/profile.d/jdk*.sh; do
        if [ -f "$profile_script" ]; then
            log "Sourcing $profile_script..."
            set +e
            . "$profile_script" 2>/dev/null
            set -e
        fi
    done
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
