#!/bin/bash
# ==============================================================================
# BCAS Application Deployment Script  (RHEL / CentOS / Rocky / Oracle Linux)
# ==============================================================================
#
# Usage:
#   1. Place this script alongside 'bcas_deployables.zip' in the same folder.
#   2. Run with:  sudo sh bcas_setup_rhel.sh   (or: sudo bash bcas_setup_rhel.sh)
#
# What this script does:
#   Phase 1 - Creates folder structure under /opt/BCAS and deploys files from ZIP
#   Phase 2 - Installs Java 21 and PostgreSQL, configures database
#   Phase 3 - Executes database scripts in order
#
# If any step fails, ALL changes are rolled back automatically.
#
# ZIP file expected structure:
#   bcas_deployables.zip
#   ├── bcas.jar
#   ├── application.properties
#   ├── BCAS_DBScripts.sql
#   ├── KeyInsertScript.sql
#   ├── outboxKeyAddtion.sql
#   └── Deploy.sh
#
# ==============================================================================

# Re-run under bash when started with 'sh' (on Ubuntu/Debian 'sh' is dash, which does
# not support 'pipefail' or arrays used below). Under bash this block does nothing.
if [ -z "$BASH_VERSION" ]; then
    if command -v bash >/dev/null 2>&1; then
        exec bash "$0" "$@"
    fi
    echo "[ERROR]   bash is required to run this script. Please install bash and re-run."
    exit 1
fi

# Exit on pipe failures so SQL errors are caught properly
set -o pipefail

# ==========================
# CONFIGURATION
# ==========================
BCAS_ROOT="/opt/BCAS"
DEPLOY_DIR="$BCAS_ROOT/BCASDeploy"
DB_SCRIPTS_DIR="$BCAS_ROOT/DBScripts"
SOFTWARE_DIR="$BCAS_ROOT/BCASSoftwaresDownloads"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ZIP_FILE="$SCRIPT_DIR/bcas_deployables.zip"
TEMP_DIR="$SCRIPT_DIR/bcas_temp_extract"

DB_NAME="bcas_db"
DB_SCHEMA="bcas"
DB_USER="admin"
DB_PASS="admin"

JAVA_VERSION="21"

# [RHEL] PostgreSQL version to use on RHEL 8/9, where PostgreSQL comes as dnf module
# streams (RHEL 8 default is the very old 10). Ignored where no such stream exists.
PG_PREFERRED_STREAM="16"
# [RHEL] Default PostgreSQL data directory on RHEL
PG_DATA_DIR="/var/lib/pgsql/data"

# JAVA_HOME is written only to the .bashrc of the user who ran 'sudo'
# (root's .bashrc when the script is run directly as root).
TARGET_USER="${SUDO_USER:-root}"
TARGET_HOME=$(getent passwd "$TARGET_USER" | cut -d: -f6)
TARGET_BASHRC="$TARGET_HOME/.bashrc"

# ==========================
# ROLLBACK TRACKING FLAGS
# ==========================
TEMP_CREATED=false
FOLDERS_CREATED=false
FILES_COPIED=false
JAVA_INSTALLED=false
JAVA_PROFILE_SET=false
POSTGRES_INSTALLED=false
PG_MODULE_CHANGED=false   # [RHEL]
PG_HBA_MODIFIED=false
PG_HBA_BACKUP=""
DB_CREATED=false

# ==========================
# LOGGING FUNCTIONS
# ==========================
log_phase() {
    echo ""
    echo "=========================================="
    echo "  $1"
    echo "=========================================="
}

log_step() {
    echo ""
    echo "------------------------------------------"
    echo "  STEP: $1"
    echo "------------------------------------------"
}

log_info() {
    echo "[INFO]    $1"
}

log_done() {
    echo "[DONE]    $1"
}

log_warn() {
    echo "[WARNING] $1"
}

log_error() {
    echo "[ERROR]   $1"
}

# ==========================
# ROLLBACK FUNCTION
# ==========================
rollback() {
    echo ""
    echo "=========================================="
    echo "  ROLLBACK: Something went wrong."
    echo "  Reverting all changes made so far..."
    echo "=========================================="

    # Rollback in reverse order of what was done

    if [ "$DB_CREATED" = true ]; then
        log_info "Rollback - Dropping database '$DB_NAME'..."
        sudo -u postgres psql -c "DROP DATABASE IF EXISTS $DB_NAME;" 2>/dev/null
        log_info "Rollback - Dropping database user '$DB_USER'..."
        sudo -u postgres psql -c "DROP ROLE IF EXISTS $DB_USER;" 2>/dev/null
    fi

    # Restore pg_hba.conf BEFORE purging PostgreSQL (otherwise the config dir is gone)
    if [ "$PG_HBA_MODIFIED" = true ] && [ -n "$PG_HBA_BACKUP" ] && [ -f "$PG_HBA_BACKUP" ]; then
        log_info "Rollback - Restoring original pg_hba.conf..."
        PG_HBA_ORIGINAL=$(echo "$PG_HBA_BACKUP" | sed 's/\.bcas_backup$//')
        if [ -f "$PG_HBA_ORIGINAL" ]; then
            cp "$PG_HBA_BACKUP" "$PG_HBA_ORIGINAL" 2>/dev/null
            chown postgres:postgres "$PG_HBA_ORIGINAL" 2>/dev/null
            systemctl reload postgresql 2>/dev/null
        fi
        rm -f "$PG_HBA_BACKUP" 2>/dev/null
    fi

    if [ "$POSTGRES_INSTALLED" = true ]; then
        log_info "Rollback - Stopping PostgreSQL service..."
        systemctl stop postgresql 2>/dev/null
        systemctl disable postgresql 2>/dev/null
        log_info "Rollback - Removing PostgreSQL packages..."
        # [RHEL] dnf/yum package names and data directory instead of apt-get / Debian paths
        $PKG remove -y postgresql-server postgresql-contrib postgresql 2>/dev/null
        rm -rf /var/lib/pgsql 2>/dev/null
    fi

    # [RHEL] Undo the PostgreSQL module stream selection
    if [ "$PG_MODULE_CHANGED" = true ]; then
        log_info "Rollback - Resetting PostgreSQL module stream..."
        dnf -y module reset postgresql 2>/dev/null
    fi

    if [ "$JAVA_PROFILE_SET" = true ]; then
        log_info "Rollback - Removing JAVA_HOME from $TARGET_BASHRC..."
        if [ -f "$TARGET_BASHRC" ]; then
            # Use specific BCAS markers to avoid removing unrelated lines
            sed -i '/# BCAS JAVA_HOME - Added by BCAS Setup/d' "$TARGET_BASHRC" 2>/dev/null
            sed -i '/export JAVA_HOME=\/opt\/BCAS\/BCASSoftwaresDownloads\/java/d' "$TARGET_BASHRC" 2>/dev/null
            sed -i '/export PATH=\$JAVA_HOME\/bin:\$PATH/d' "$TARGET_BASHRC" 2>/dev/null
        fi
    fi

    if [ "$JAVA_INSTALLED" = true ]; then
        log_info "Rollback - Removing Java $JAVA_VERSION..."
        # [RHEL] dnf/yum package names instead of apt-get
        $PKG remove -y java-${JAVA_VERSION}-openjdk-devel java-${JAVA_VERSION}-openjdk java-${JAVA_VERSION}-openjdk-headless 2>/dev/null
    fi

    if [ "$FOLDERS_CREATED" = true ]; then
        log_info "Rollback - Removing $BCAS_ROOT directory..."
        rm -rf "$BCAS_ROOT"
    fi

    if [ "$TEMP_CREATED" = true ]; then
        log_info "Rollback - Removing temporary extraction folder..."
        rm -rf "$TEMP_DIR"
    fi

    echo ""
    echo "=========================================="
    echo "  ROLLBACK COMPLETED."
    echo "  All changes have been reverted."
    echo "=========================================="
    exit 1
}

# ==============================================================================
# PRE-FLIGHT CHECKS
# ==============================================================================
START_TIME=$(date +%s)

echo ""
echo "=========================================="
echo "  BCAS Application Deployment"
echo "=========================================="
echo "  Target Root : $BCAS_ROOT"
echo "  ZIP File    : $ZIP_FILE"
echo "  Date        : $(date '+%Y-%m-%d %H:%M:%S')"
echo "=========================================="
echo ""
echo "  Execution Plan:"
echo "  Phase 1 - Create folder structure, extract ZIP, copy files"
echo "  Phase 2 - Install OpenJDK $JAVA_VERSION and PostgreSQL"
echo "  Phase 3 - Execute database scripts (tables, keys, outbox)"
echo ""
echo "  If any phase fails, all changes will be rolled back."
echo "=========================================="
echo ""

# Check if running as root / sudo
if [ "$(id -u)" -ne 0 ]; then
    log_error "This script must be run with sudo."
    log_error "Usage: sudo bash $0"
    exit 1
fi
log_info "Running with root privileges."

# [RHEL] Detect package manager (dnf on RHEL 8+, yum on older systems)
if command -v dnf >/dev/null 2>&1; then
    PKG="dnf"
elif command -v yum >/dev/null 2>&1; then
    PKG="yum"
else
    log_error "Neither 'dnf' nor 'yum' found. This script is for RHEL-family systems."
    exit 1
fi
log_info "Package manager: $PKG"

# Check if ZIP file exists alongside this script
if [ ! -f "$ZIP_FILE" ]; then
    log_error "ZIP file not found at: $ZIP_FILE"
    log_error "Please place 'bcas_deployables.zip' in the same folder as this script."
    exit 1
fi
log_info "Found ZIP file: $ZIP_FILE"

# Check and install 'unzip' if needed
log_info "Checking for 'unzip' utility..."
if ! command -v unzip >/dev/null 2>&1; then
    log_info "'unzip' not found. Installing it now..."
    # [RHEL] dnf/yum instead of apt-get
    $PKG install -y -q unzip
    if [ $? -ne 0 ]; then
        log_error "Failed to install 'unzip'. Please install it manually and re-run."
        exit 1
    fi
fi
log_info "'unzip' utility is available."

# ==============================================================================
# PHASE 1: CREATE FOLDER STRUCTURE AND DEPLOY FILES
# ==============================================================================
log_phase "PHASE 1: Folder Structure and File Deployment"

# --- Step 1.1: Extract ZIP to temporary folder ---
log_step "Extracting ZIP file"
log_info "Creating temporary extraction folder at: $TEMP_DIR"
mkdir -p "$TEMP_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to create temporary folder: $TEMP_DIR"
    rollback
fi
TEMP_CREATED=true

log_info "Extracting bcas_deployables.zip..."
unzip -o -q "$ZIP_FILE" -d "$TEMP_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to extract ZIP file."
    rollback
fi
log_done "ZIP extracted successfully."

# --- Step 1.2: Verify all required files are present in the ZIP ---
log_step "Verifying ZIP contents"

REQUIRED_FILES=("bcas.jar" "application.properties" "Deploy.sh" "BCAS_DBScripts.sql" "KeyInsertScript.sql" "outboxKeyAddtion.sql")
ALL_FOUND=true

for file in "${REQUIRED_FILES[@]}"; do
    FOUND=$(find "$TEMP_DIR" -maxdepth 2 -type f -name "$file" | head -n 1)
    if [ -z "$FOUND" ]; then
        log_error "Required file '$file' is MISSING from the ZIP archive."
        ALL_FOUND=false
    else
        log_info "Found: $file"
    fi
done

if [ "$ALL_FOUND" = false ]; then
    log_error "One or more required files are missing. Cannot proceed."
    rollback
fi
log_done "All required files verified."

# --- Step 1.3: Create folder structure ---
log_step "Creating folder structure"

log_info "Creating $BCAS_ROOT..."
mkdir -p "$BCAS_ROOT"
if [ $? -ne 0 ]; then
    log_error "Failed to create $BCAS_ROOT"
    rollback
fi

log_info "Creating $SOFTWARE_DIR..."
mkdir -p "$SOFTWARE_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to create $SOFTWARE_DIR"
    rollback
fi

log_info "Creating $DEPLOY_DIR..."
mkdir -p "$DEPLOY_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to create $DEPLOY_DIR"
    rollback
fi

log_info "Creating $DB_SCRIPTS_DIR..."
mkdir -p "$DB_SCRIPTS_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to create $DB_SCRIPTS_DIR"
    rollback
fi
FOLDERS_CREATED=true

log_done "Folder structure created:"
log_info "  $BCAS_ROOT/"
log_info "  |-- BCASSoftwaresDownloads/"
log_info "  |-- BCASDeploy/"
log_info "  |-- DBScripts/"

# --- Step 1.4: Copy files to their target directories ---
log_step "Copying files to target directories"

# Helper function: find file in temp dir and copy to destination
find_and_copy() {
    local filename="$1"
    local dest_dir="$2"
    local src
    src=$(find "$TEMP_DIR" -maxdepth 2 -type f -name "$filename" | head -n 1)
    if [ -n "$src" ]; then
        cp "$src" "$dest_dir/"
        chmod 777 "$dest_dir/$filename"
        log_info "Copied $filename --> $dest_dir/"
    else
        log_error "Could not find $filename during copy."
        rollback
    fi
}

# Copy application files to BCASDeploy
log_info "Copying application files to $DEPLOY_DIR..."
find_and_copy "bcas.jar" "$DEPLOY_DIR"
find_and_copy "application.properties" "$DEPLOY_DIR"
find_and_copy "Deploy.sh" "$DEPLOY_DIR"

# Copy SQL files to DBScripts
log_info "Copying database scripts to $DB_SCRIPTS_DIR..."
find_and_copy "BCAS_DBScripts.sql" "$DB_SCRIPTS_DIR"
find_and_copy "KeyInsertScript.sql" "$DB_SCRIPTS_DIR"
find_and_copy "outboxKeyAddtion.sql" "$DB_SCRIPTS_DIR"

FILES_COPIED=true

# Set permissions on all directories
chmod 777 "$BCAS_ROOT"
chmod 777 "$SOFTWARE_DIR"
chmod 777 "$DEPLOY_DIR"
chmod 777 "$DB_SCRIPTS_DIR"

log_done "All files copied and permissions set."

# --- Step 1.5: Clean up temporary folder ---
log_step "Cleaning up temporary extraction folder"
rm -rf "$TEMP_DIR"
TEMP_CREATED=false
log_done "Temporary folder removed."

log_done "PHASE 1 COMPLETED - Folder structure ready and files deployed."

# ==============================================================================
# PHASE 2: INSTALL JAVA AND POSTGRESQL
# ==============================================================================
log_phase "PHASE 2: Installing Java $JAVA_VERSION and PostgreSQL"

# --- Step 2.1: Update system packages ---
log_step "Updating system package lists"
# [RHEL] 'dnf makecache' is the equivalent of 'apt-get update'
$PKG makecache -y
if [ $? -ne 0 ]; then
    log_error "Failed to update package lists."
    rollback
fi
log_done "Package lists updated."

# --- Step 2.2: Install Java ---
log_step "Installing OpenJDK $JAVA_VERSION"

# [RHEL] RHEL package names instead of openjdk-21-jdk
log_info "Running: $PKG install java-${JAVA_VERSION}-openjdk java-${JAVA_VERSION}-openjdk-devel"
$PKG install -y java-${JAVA_VERSION}-openjdk java-${JAVA_VERSION}-openjdk-devel
if [ $? -ne 0 ]; then
    log_error "Failed to install OpenJDK $JAVA_VERSION."
    rollback
fi
JAVA_INSTALLED=true
log_done "OpenJDK $JAVA_VERSION installed."

# Find the actual Java installation path
# [RHEL] Use the Java 21 folder directly ('which' may be missing on minimal RHEL,
# and another Java version may be the system default)
if [ -e "/usr/lib/jvm/java-${JAVA_VERSION}-openjdk/bin/java" ]; then
    JAVA_SYSTEM_PATH=$(readlink -f "/usr/lib/jvm/java-${JAVA_VERSION}-openjdk")
else
    JAVA_SYSTEM_PATH=$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")
fi
log_info "Java is installed at: $JAVA_SYSTEM_PATH"

# Create a symlink in BCASSoftwaresDownloads pointing to Java installation
log_info "Creating symlink in BCASSoftwaresDownloads..."
ln -sfn "$JAVA_SYSTEM_PATH" "$SOFTWARE_DIR/java"
log_info "Symlink created: $SOFTWARE_DIR/java --> $JAVA_SYSTEM_PATH"

JAVA_HOME_VALUE="$SOFTWARE_DIR/java"

# --- Step 2.3: Configure JAVA_HOME in the logged-in user's .bashrc ---
log_step "Configuring JAVA_HOME environment variable"

log_info "JAVA_HOME will be set to: $JAVA_HOME_VALUE"
log_info "Writing JAVA_HOME to $TARGET_BASHRC (user: $TARGET_USER)"

if [ -z "$TARGET_HOME" ] || [ ! -d "$TARGET_HOME" ]; then
    log_error "Home directory of user '$TARGET_USER' not found."
    rollback
fi

# Create the .bashrc if the user does not have one yet, owned by that user
if [ ! -f "$TARGET_BASHRC" ]; then
    touch "$TARGET_BASHRC"
    chown "$TARGET_USER": "$TARGET_BASHRC"
fi
JAVA_PROFILE_SET=true

# Remove old BCAS entries if any
sed -i '/# BCAS JAVA_HOME - Added by BCAS Setup/d' "$TARGET_BASHRC" 2>/dev/null
sed -i '/JAVA_HOME=.*BCASSoftwaresDownloads/d' "$TARGET_BASHRC" 2>/dev/null

# Append new entries
echo "" >> "$TARGET_BASHRC"
echo "# BCAS JAVA_HOME - Added by BCAS Setup" >> "$TARGET_BASHRC"
echo "export JAVA_HOME=$JAVA_HOME_VALUE" >> "$TARGET_BASHRC"
echo "export PATH=\$JAVA_HOME/bin:\$PATH" >> "$TARGET_BASHRC"

log_info "Updated .bashrc for user: $TARGET_USER"

# Export for current session
export JAVA_HOME="$JAVA_HOME_VALUE"
export PATH="$JAVA_HOME/bin:$PATH"

log_info "Verifying Java installation..."
JAVA_VER=$(java -version 2>&1 | head -n 1)
log_info "Java version: $JAVA_VER"
log_done "Java $JAVA_VERSION setup completed."

# --- Step 2.4: Install PostgreSQL ---
log_step "Installing PostgreSQL"

# [RHEL] On RHEL 8/9 pick a recent PostgreSQL module stream if it is offered
if [ "$PKG" = "dnf" ] && dnf module list postgresql 2>/dev/null | grep -qE "^postgresql +${PG_PREFERRED_STREAM}( |$)"; then
    log_info "Enabling PostgreSQL $PG_PREFERRED_STREAM module stream..."
    dnf -y module reset postgresql
    dnf -y module enable postgresql:${PG_PREFERRED_STREAM}
    if [ $? -ne 0 ]; then
        log_error "Failed to enable PostgreSQL $PG_PREFERRED_STREAM module stream."
        rollback
    fi
    PG_MODULE_CHANGED=true
fi

# [RHEL] RHEL package names instead of postgresql
log_info "Running: $PKG install postgresql-server postgresql-contrib"
$PKG install -y postgresql-server postgresql-contrib
if [ $? -ne 0 ]; then
    log_error "Failed to install PostgreSQL."
    rollback
fi
POSTGRES_INSTALLED=true

# Create a symlink in BCASSoftwaresDownloads for PostgreSQL
PG_BIN_PATH=$(pg_config --bindir 2>/dev/null)
if [ -n "$PG_BIN_PATH" ]; then
    PG_BASE_PATH=$(echo "$PG_BIN_PATH" | sed 's|/bin$||')
    ln -sfn "$PG_BASE_PATH" "$SOFTWARE_DIR/postgresql"
    log_info "Symlink created: $SOFTWARE_DIR/postgresql --> $PG_BASE_PATH"
fi

log_info "Verifying PostgreSQL installation..."
PG_VER=$(psql --version 2>&1 | head -n 1)
log_info "PostgreSQL version: $PG_VER"
log_done "PostgreSQL installed."

# --- Step 2.5: Start PostgreSQL service ---
log_step "Starting PostgreSQL service"

# [RHEL] On RHEL the database cluster is not created automatically on install
if [ ! -f "$PG_DATA_DIR/PG_VERSION" ]; then
    log_info "Initialising PostgreSQL data directory..."
    postgresql-setup --initdb
    if [ $? -ne 0 ]; then
        log_error "Failed to initialise PostgreSQL data directory."
        rollback
    fi
fi

systemctl enable postgresql
systemctl start postgresql
if [ $? -ne 0 ]; then
    log_error "Failed to start PostgreSQL service."
    rollback
fi

# Wait a moment for PostgreSQL to fully start
sleep 2
log_done "PostgreSQL service is running."

# --- Step 2.6: Configure pg_hba.conf for password authentication ---
log_step "Configuring PostgreSQL authentication"

# Find pg_hba.conf location
PG_HBA_FILE=$(sudo -u postgres psql -t -A -c "SHOW hba_file;" 2>/dev/null | xargs)

if [ -z "$PG_HBA_FILE" ] || [ ! -f "$PG_HBA_FILE" ]; then
    # Fallback: search for it
    # [RHEL] RHEL keeps pg_hba.conf under /var/lib/pgsql, not /etc/postgresql
    PG_HBA_FILE=$(find /var/lib/pgsql -name pg_hba.conf 2>/dev/null | head -n 1)
fi

if [ -z "$PG_HBA_FILE" ] || [ ! -f "$PG_HBA_FILE" ]; then
    log_error "Could not locate pg_hba.conf file."
    rollback
fi
log_info "Found pg_hba.conf at: $PG_HBA_FILE"

# Backup original pg_hba.conf
PG_HBA_BACKUP="${PG_HBA_FILE}.bcas_backup"
cp "$PG_HBA_FILE" "$PG_HBA_BACKUP"
log_info "Backed up pg_hba.conf to: $PG_HBA_BACKUP"

# Add md5 authentication rules for the BCAS admin user at the top of the file
# This allows password-based login for the admin user on bcas_db
TEMP_HBA="$SCRIPT_DIR/.bcas_temp_hba"
cat > "$TEMP_HBA" <<HBAEOF
# BCAS Application - Added by BCAS Setup
local   $DB_NAME    $DB_USER                            md5
host    $DB_NAME    $DB_USER    127.0.0.1/32            md5
host    $DB_NAME    $DB_USER    ::1/128                 md5
HBAEOF
cat "$PG_HBA_FILE" >> "$TEMP_HBA"
# [RHEL] Write into the existing file instead of 'mv', so the file keeps its
# SELinux label (a moved file keeps the label of /opt and PostgreSQL may not read it)
cat "$TEMP_HBA" > "$PG_HBA_FILE"
rm -f "$TEMP_HBA"
chown postgres:postgres "$PG_HBA_FILE"
chmod 640 "$PG_HBA_FILE"
PG_HBA_MODIFIED=true

# Reload PostgreSQL to apply pg_hba.conf changes
systemctl reload postgresql
sleep 1
log_done "PostgreSQL authentication configured for BCAS."

# --- Step 2.7: Create database user, database, and schema ---
log_step "Setting up database"

log_info "Creating database user '$DB_USER'..."
sudo -u postgres psql -c "CREATE ROLE $DB_USER WITH LOGIN PASSWORD '$DB_PASS';" 2>/dev/null
if [ $? -ne 0 ]; then
    log_warn "User '$DB_USER' may already exist. Updating password..."
    sudo -u postgres psql -c "ALTER ROLE $DB_USER WITH LOGIN PASSWORD '$DB_PASS';" 2>/dev/null
fi
log_info "Database user '$DB_USER' is ready."

log_info "Creating database '$DB_NAME' owned by '$DB_USER'..."
sudo -u postgres psql -c "CREATE DATABASE $DB_NAME OWNER $DB_USER;" 2>/dev/null
if [ $? -ne 0 ]; then
    # Check if DB already exists
    DB_EXISTS=$(sudo -u postgres psql -t -A -c "SELECT 1 FROM pg_database WHERE datname='$DB_NAME';" 2>/dev/null | xargs)
    if [ "$DB_EXISTS" = "1" ]; then
        log_warn "Database '$DB_NAME' already exists. Continuing..."
    else
        log_error "Failed to create database '$DB_NAME'."
        rollback
    fi
fi
DB_CREATED=true
log_info "Database '$DB_NAME' is ready."

log_info "Creating schema '$DB_SCHEMA' in database '$DB_NAME'..."
sudo -u postgres psql -d "$DB_NAME" -c "CREATE SCHEMA IF NOT EXISTS $DB_SCHEMA AUTHORIZATION $DB_USER;"
if [ $? -ne 0 ]; then
    log_error "Failed to create schema '$DB_SCHEMA'."
    rollback
fi
log_info "Schema '$DB_SCHEMA' created."

log_info "Granting privileges to user '$DB_USER' on schema '$DB_SCHEMA'..."
sudo -u postgres psql -d "$DB_NAME" -c "GRANT ALL PRIVILEGES ON SCHEMA $DB_SCHEMA TO $DB_USER;"
sudo -u postgres psql -d "$DB_NAME" -c "GRANT ALL PRIVILEGES ON DATABASE $DB_NAME TO $DB_USER;"
sudo -u postgres psql -d "$DB_NAME" -c "ALTER DEFAULT PRIVILEGES IN SCHEMA $DB_SCHEMA GRANT ALL ON TABLES TO $DB_USER;"
sudo -u postgres psql -d "$DB_NAME" -c "ALTER DEFAULT PRIVILEGES IN SCHEMA $DB_SCHEMA GRANT ALL ON SEQUENCES TO $DB_USER;"

# Set default search_path for the admin user to use the bcas schema
log_info "Setting default search_path for user '$DB_USER' to '$DB_SCHEMA'..."
sudo -u postgres psql -d "$DB_NAME" -c "ALTER ROLE $DB_USER SET search_path TO $DB_SCHEMA, public;"

log_done "Database setup completed."
log_info "  Database : $DB_NAME"
log_info "  Schema   : $DB_SCHEMA"
log_info "  User     : $DB_USER"
log_info "  Password : $DB_PASS"

log_done "PHASE 2 COMPLETED - Java and PostgreSQL installed and configured."

# ==============================================================================
# PHASE 3: EXECUTE DATABASE SCRIPTS
# ==============================================================================
log_phase "PHASE 3: Executing Database Scripts"

# --- Step 3.1: Execute BCAS_DBScripts.sql (creates tables) ---
log_step "Executing BCAS_DBScripts.sql"
log_info "This script creates the database tables in schema '$DB_SCHEMA'..."

log_info "Running SQL against database '$DB_NAME' with schema '$DB_SCHEMA'..."
(echo "SET search_path TO $DB_SCHEMA, public;" && cat "$DB_SCRIPTS_DIR/BCAS_DBScripts.sql") | \
    PGPASSWORD="$DB_PASS" psql -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 2>&1
SQL_RESULT=$?

if [ $SQL_RESULT -ne 0 ]; then
    log_error "Failed to execute BCAS_DBScripts.sql."
    rollback
fi
log_done "BCAS_DBScripts.sql executed successfully."

# ------------------------------------------------------------------------------
# NOTE: The original script was cut off at this point. Steps 3.2 and 3.3 below
# follow the same pattern as Step 3.1. Compare with the original before use.
# ------------------------------------------------------------------------------

# --- Step 3.2: Execute KeyInsertScript.sql (inserts keys) ---
log_step "Executing KeyInsertScript.sql"
log_info "This script inserts the application keys..."

(echo "SET search_path TO $DB_SCHEMA, public;" && cat "$DB_SCRIPTS_DIR/KeyInsertScript.sql") | \
    PGPASSWORD="$DB_PASS" psql -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 2>&1
SQL_RESULT=$?

if [ $SQL_RESULT -ne 0 ]; then
    log_error "Failed to execute KeyInsertScript.sql."
    rollback
fi
log_done "KeyInsertScript.sql executed successfully."

# --- Step 3.3: Execute outboxKeyAddtion.sql (adds outbox keys) ---
log_step "Executing outboxKeyAddtion.sql"
log_info "This script adds the outbox keys..."

(echo "SET search_path TO $DB_SCHEMA, public;" && cat "$DB_SCRIPTS_DIR/outboxKeyAddtion.sql") | \
    PGPASSWORD="$DB_PASS" psql -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 2>&1
SQL_RESULT=$?

if [ $SQL_RESULT -ne 0 ]; then
    log_error "Failed to execute outboxKeyAddtion.sql."
    rollback
fi
log_done "outboxKeyAddtion.sql executed successfully."

log_done "PHASE 3 COMPLETED - Database scripts executed."

# ==============================================================================
# DEPLOYMENT SUMMARY
# ==============================================================================
END_TIME=$(date +%s)
ELAPSED=$((END_TIME - START_TIME))

echo ""
echo "=========================================="
echo "  BCAS DEPLOYMENT COMPLETED SUCCESSFULLY"
echo "=========================================="
echo "  Time taken : $((ELAPSED / 60)) min $((ELAPSED % 60)) sec"
echo "  App folder : $DEPLOY_DIR"
echo "  JAVA_HOME  : $JAVA_HOME_VALUE"
echo "  Database   : $DB_NAME (schema: $DB_SCHEMA)"
echo ""
echo "  Run 'source ~/.bashrc' or log in again to load JAVA_HOME."
echo "=========================================="
exit 0
