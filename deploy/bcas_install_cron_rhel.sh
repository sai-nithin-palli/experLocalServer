#!/bin/sh
# ==============================================================================
# BCAS Cron Job Installer (RHEL / CentOS / Rocky / Alma)
# ==============================================================================
#
# Purpose:
#   Installs a @reboot cron job for root so that the BCAS application
#   automatically starts after every system reboot.
#
# Target OS:
#   RHEL, CentOS, Rocky Linux, AlmaLinux and derivatives
#
# Usage:
#   sudo sh bcas_install_cron_rhel.sh
#
# What it does:
#   1. Ensures cronie is installed and crond service is enabled/running
#   2. Copies bcas_start_rhel.sh to /opt/BCAS/BCASDeploy/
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
START_SCRIPT="bcas_start_rhel.sh"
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
# 1. Ensure cronie is installed and crond is enabled/running
# ----------------------------------------------------------
# RHEL uses the 'cronie' package which provides the 'crond' service
if ! rpm -q cronie >/dev/null 2>&1; then
    echo "[INFO] cronie package not found. Installing..."
    if command -v dnf >/dev/null 2>&1; then
        dnf install -y cronie
    elif command -v yum >/dev/null 2>&1; then
        yum install -y cronie
    else
        echo "[ERROR] Neither dnf nor yum found. Cannot install cronie."
        echo "        Please install manually: sudo yum install cronie"
        exit 1
    fi
    if ! rpm -q cronie >/dev/null 2>&1; then
        echo "[ERROR] Failed to install cronie. Please install it manually: sudo dnf install cronie"
        exit 1
    fi
    echo "[DONE] cronie installed."
else
    echo "[INFO] cronie package is already installed."
fi

# Enable crond service if not enabled
if ! systemctl is-enabled crond >/dev/null 2>&1; then
    echo "[INFO] Enabling crond service..."
    systemctl enable crond
    echo "[DONE] crond service enabled."
fi

# Start crond service if not running
if ! systemctl is-active crond >/dev/null 2>&1; then
    echo "[INFO] Starting crond service..."
    systemctl start crond
    echo "[DONE] crond service started."
else
    echo "[INFO] crond service is already running."
fi

# ----------------------------------------------------------
# 2. Copy bcas_start_rhel.sh to the deploy directory
# ----------------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SOURCE_SCRIPT="$SCRIPT_DIR/$START_SCRIPT"

if [ ! -f "$SOURCE_SCRIPT" ]; then
    echo "[ERROR] $START_SCRIPT not found at: $SOURCE_SCRIPT"
    echo "        Please ensure bcas_start_rhel.sh is in the same folder as this script."
    exit 1
fi

if [ ! -d "$DEPLOY_DIR" ]; then
    echo "[ERROR] $DEPLOY_DIR not found. Run bcas_setup_rhel.sh first."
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
# 3. SELinux — set correct file context on deployed scripts
# ----------------------------------------------------------
# RHEL has SELinux enforcing by default. Cron scripts need the
# correct SELinux context to execute properly.
if command -v restorecon >/dev/null 2>&1; then
    echo "[INFO] Restoring SELinux context on deployed files..."
    restorecon -v "$DEPLOY_DIR/$START_SCRIPT"
    echo "[DONE] SELinux context restored."
fi

# ----------------------------------------------------------
# 4. Install the @reboot cron job for root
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
echo "  (RHEL / CentOS / Rocky / Alma)"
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
echo "  RHEL-specific notes:"
echo "    - crond service: systemctl status crond"
echo "    - SELinux check: sudo ausearch -m avc -ts recent"
echo "    - Firewall:      sudo firewall-cmd --list-ports"
echo ""
echo "=========================================="

exit 0
