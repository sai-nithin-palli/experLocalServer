#!/bin/sh
# ==============================================================================
# BCAS Cron Job Installer (Ubuntu / Debian)
# ==============================================================================
#
# Purpose:
#   Installs a @reboot cron job for root so that the BCAS application
#   automatically starts after every system reboot.
#
# Target OS:
#   Ubuntu / Debian and derivatives
#
# Usage:
#   sudo sh bcas_install_cron.sh
#
# What it does:
#   1. Ensures the cron daemon is enabled and running
#   2. Copies bcas_start.sh to /opt/BCAS/BCASDeploy/
#   3. Adds a @reboot entry to root's crontab
#
# To verify after running:
#   sudo crontab -l
#
# To remove the cron job later:
#   sudo crontab -e   (and delete the BCAS line)
#
# ==============================================================================

DEPLOY_DIR="/opt/BCAS/BCASDeploy"
START_SCRIPT="bcas_start.sh"
CRON_MARKER="# BCAS Auto-Start on Reboot"

# ----------------------------------------------------------
# Pre-flight checks
# ----------------------------------------------------------
if [ "$(id -u)" -ne 0 ]; then
    echo "[ERROR] This script must be run with sudo."
    echo "Usage: sudo sh $0"
    exit 1
fi

# ----------------------------------------------------------
# 1. Ensure cron is installed and the cron daemon is enabled and running
# ----------------------------------------------------------
if ! command -v crontab >/dev/null 2>&1; then
    echo "[INFO] cron package not found. Installing..."
    apt-get update -y -qq && apt-get install -y -qq cron
    if ! command -v crontab >/dev/null 2>&1; then
        echo "[ERROR] Failed to install cron. Please install it manually: sudo apt-get install cron"
        exit 1
    fi
    echo "[DONE] cron installed."
fi

if command -v systemctl >/dev/null 2>&1; then
    if ! systemctl is-active cron >/dev/null 2>&1; then
        echo "[INFO] Starting cron service..."
        systemctl enable cron
        systemctl start cron
        echo "[DONE] cron service started and enabled."
    else
        echo "[INFO] cron service is already running."
    fi
fi

# ----------------------------------------------------------
# 2. Copy bcas_start.sh to the deploy directory
# ----------------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SOURCE_SCRIPT="$SCRIPT_DIR/$START_SCRIPT"

if [ ! -f "$SOURCE_SCRIPT" ]; then
    echo "[ERROR] $START_SCRIPT not found at: $SOURCE_SCRIPT"
    echo "        Please ensure bcas_start.sh is in the same folder as this script."
    exit 1
fi

if [ ! -d "$DEPLOY_DIR" ]; then
    echo "[ERROR] $DEPLOY_DIR not found. Run bcas_setup.sh first."
    exit 1
fi

echo "[INFO] Copying $START_SCRIPT to $DEPLOY_DIR/..."
if ! cp "$SOURCE_SCRIPT" "$DEPLOY_DIR/$START_SCRIPT"; then
    echo "[ERROR] Failed to copy $START_SCRIPT to $DEPLOY_DIR/"
    exit 1
fi
chmod 755 "$DEPLOY_DIR/$START_SCRIPT"
echo "[DONE] $START_SCRIPT copied to $DEPLOY_DIR/"

# ----------------------------------------------------------
# 3. Install the @reboot cron job for root
# ----------------------------------------------------------
echo ""
echo "[INFO] Checking if cron job already exists..."

# Get current root crontab (suppress error if empty)
CURRENT_CRON=$(crontab -l 2>/dev/null || true)

if echo "$CURRENT_CRON" | grep -qF "$START_SCRIPT"; then
    echo "[INFO] Cron job for BCAS already exists. Skipping installation."
    echo ""
    echo "Current cron entry:"
    echo "$CURRENT_CRON" | grep "$START_SCRIPT"
else
    echo "[INFO] Installing @reboot cron job..."

    # Append the new cron entry (printf keeps existing entries byte-for-byte;
    # dash's echo would interpret backslashes in them)
    if ! (
        printf '%s\n' "$CURRENT_CRON"
        echo ""
        echo "$CRON_MARKER"
        echo "@reboot /bin/sh $DEPLOY_DIR/$START_SCRIPT"
    ) | crontab -; then
        echo "[ERROR] Failed to install the cron job."
        exit 1
    fi

    echo "[DONE] Cron job installed successfully."
fi

echo ""
echo "=========================================="
echo "  BCAS Auto-Start Cron Job Installed"
echo "=========================================="
echo ""
echo "  Cron entry:"
echo "    @reboot /bin/sh $DEPLOY_DIR/$START_SCRIPT"
echo ""
echo "  This will automatically start the BCAS application"
echo "  every time the system reboots."
echo ""
echo "  Logs are written to:"
echo "    $DEPLOY_DIR/bcas_autostart.log"
echo ""
echo "  To verify:  sudo crontab -l"
echo "  To remove:  sudo crontab -e  (delete the BCAS line)"
echo ""
echo "=========================================="

exit 0
