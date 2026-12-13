#!/bin/bash
# ==============================================================================
# BCAS Application Deployment Script - OFFLINE  (RHEL / CentOS / Rocky / Oracle Linux)
# ==============================================================================
#
# Same deployment as bcas_setup_rhel.sh, but the server needs NO internet access:
# Java and PostgreSQL are installed from 'bcas_softwares_rhel.zip', which is created on a
# Windows machine with bcas_build_offline_bundle_rhel.ps1.
#
# Usage:
#   1. Place these files together in one folder on the server:
#        bcas_setup_rhel_offline.sh   (this script)
#        bcas_deployables.zip         (application files)
#        bcas_softwares_rhel.zip           (Java + PostgreSQL, built for this server's version)
#   2. Run with:  sudo sh bcas_setup_rhel_offline.sh   (or: sudo bash bcas_setup_rhel_offline.sh)
#
# What this script does:
#   Phase 1 - Creates folder structure under /opt/BCAS and deploys files from both ZIPs
#   Phase 2 - Installs Java 21 and PostgreSQL 16 (offline), configures database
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
#   bcas_softwares_rhel.zip        (created by bcas_build_offline_bundle_rhel.ps1)
#   └── bcas_softwares/
#       ├── manifest.txt
#       ├── SHA256SUMS
#       ├── java/OpenJDK21U-jdk_x64_linux_hotspot_<version>.tar.gz
#       └── postgresql/repo/            (PostgreSQL 16 RPMs + dependencies, with repodata)
#
# Lines marked [OFFLINE] are the differences from bcas_setup_rhel.sh.
#
# ==============================================================================

# Re-run under bash when started with 'sh' (on Ubuntu/Debian 'sh' is dash, which does
# not support 'pipefail' or arrays used below). Under bash this block does nothing.
# [OFFLINE] Also re-run when 'sh' is bash in POSIX mode (RHEL 8), which is missing some
# bash features.
if [ -z "$BASH_VERSION" ] || { [ -z "$BCAS_BASH_REEXEC" ] && case ":$SHELLOPTS:" in *:posix:*) true ;; *) false ;; esac; }; then
    if command -v bash >/dev/null 2>&1; then
        BCAS_BASH_REEXEC=1 exec bash "$0" "$@"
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

# [OFFLINE] Software bundle with Java and PostgreSQL
SOFTWARE_ZIP_FILE="$SCRIPT_DIR/bcas_softwares_rhel.zip"
SOFTWARE_TEMP_DIR="$SCRIPT_DIR/bcas_softwares_temp_extract"
SOFTWARE_BUNDLE_DIR="$SOFTWARE_TEMP_DIR/bcas_softwares"
OFFLINE_REPO_DIR="$SOFTWARE_DIR/postgresql-repo"
BASHRC_BACKUP="$SOFTWARE_DIR/.bashrc.bcas_backup"
OFFLINE_REPOS_D="$SOFTWARE_DIR/.bcas-offline-repos.d"

DB_NAME="bcas_db"
DB_SCHEMA="bcas"
DB_USER="admin"
DB_PASS="admin"

JAVA_VERSION="21"

# [OFFLINE] PostgreSQL 16 from the official PGDG packages (same major version as the
# 'postgresql:16' module stream used by bcas_setup_rhel.sh)
PG_MAJOR="16"
PG_HOME="/usr/pgsql-${PG_MAJOR}"
PG_SERVICE="postgresql-${PG_MAJOR}"
PSQL="$PG_HOME/bin/psql"
PG_PACKAGES="postgresql${PG_MAJOR} postgresql${PG_MAJOR}-server postgresql${PG_MAJOR}-contrib"
# Default PostgreSQL data directory of the PGDG packages
PG_DATA_DIR="/var/lib/pgsql/${PG_MAJOR}/data"

# JAVA_HOME is written only to the .bashrc of the user who ran 'sudo'
# (root's .bashrc when the script is run directly as root).
TARGET_USER="${SUDO_USER:-root}"
TARGET_HOME=$(getent passwd "$TARGET_USER" | cut -d: -f6)
TARGET_BASHRC="$TARGET_HOME/.bashrc"

# ==========================
# ROLLBACK TRACKING FLAGS
# ==========================
TEMP_CREATED=false
SOFTWARE_TEMP_CREATED=false   # [OFFLINE]
FOLDERS_CREATED=false
FILES_COPIED=false
JAVA_INSTALLED=false
JAVA_ALTERNATIVES_SET=false   # [OFFLINE]
JAVA_PROFILE_SET=false
BASHRC_EXISTED=false          # [OFFLINE]
POSTGRES_INSTALLED=false
PG_NEW_PACKAGES=""            # [OFFLINE] exact list of packages this script installed
PG_UPGRADED_PACKAGES=""       # [OFFLINE] installed packages that had to be upgraded
PG_LINKS_CREATED=""           # [OFFLINE] /usr/bin links created for psql / pg_isready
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
# [OFFLINE] HELPER FUNCTIONS
# ==========================

# Extract a ZIP with whatever the server has: 'unzip' cannot be installed without internet,
# but bsdtar or Python (always present on RHEL 8+, it runs dnf) work just as well.
UNZIP_TOOL=""
detect_unzip_tool() {
    if command -v unzip >/dev/null 2>&1; then
        UNZIP_TOOL="unzip"
    elif command -v bsdtar >/dev/null 2>&1; then
        UNZIP_TOOL="bsdtar"
    elif command -v python3 >/dev/null 2>&1; then
        UNZIP_TOOL="python3"
    elif [ -x /usr/libexec/platform-python ]; then
        UNZIP_TOOL="/usr/libexec/platform-python"
    fi
}

extract_zip() {
    local zip="$1"
    local dest="$2"
    case "$UNZIP_TOOL" in
        unzip)  unzip -o -q "$zip" -d "$dest" ;;
        bsdtar) bsdtar -xf "$zip" -C "$dest" ;;
        *)      "$UNZIP_TOOL" -I -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1]).extractall(sys.argv[2])' "$zip" "$dest" ;;
    esac
}

# Compare a package list saved before an install with the current one. Prints the
# packages that are new ('new') or now have a different version ('upgraded').
changed_packages() {
    local kind="$1"
    local before_file="$2"
    list_installed_packages | comm -13 "$before_file" - | awk -F= -v kind="$kind" '
        NR == FNR { seen[$1] = 1; next }
        $1 != "" && ((kind == "new" && !seen[$1]) || (kind == "upgraded" && seen[$1])) { print $1 }
    ' "$before_file" - | sort -u | xargs
}

# Read KEY=value from the bundle manifest (the file is parsed, never executed)
manifest_value() {
    grep -E "^$1=" "$SOFTWARE_BUNDLE_DIR/manifest.txt" 2>/dev/null | head -n 1 | cut -d= -f2- | tr -d '\r'
}

# List installed packages, one 'name.arch=version' per line
list_installed_packages() {
    rpm -qa --qf '%{NAME}.%{ARCH}=%{VERSION}-%{RELEASE}\n' 2>/dev/null | sort -u
}

# ==========================
# ROLLBACK FUNCTION
# ==========================
rollback() {
    # Ignore further Ctrl+C while rolling back
    trap '' INT TERM

    echo ""
    echo "=========================================="
    echo "  ROLLBACK: Something went wrong."
    echo "  Reverting all changes made so far..."
    echo "=========================================="

    # Rollback in reverse order of what was done

    if [ "$DB_CREATED" = true ]; then
        log_info "Rollback - Dropping database '$DB_NAME'..."
        sudo -u postgres "$PSQL" -c "DROP DATABASE IF EXISTS $DB_NAME;" 2>/dev/null
        log_info "Rollback - Dropping database user '$DB_USER'..."
        sudo -u postgres "$PSQL" -c "DROP ROLE IF EXISTS $DB_USER;" 2>/dev/null
    fi

    # Restore pg_hba.conf BEFORE removing PostgreSQL (otherwise the config dir is gone)
    if [ "$PG_HBA_MODIFIED" = true ] && [ -n "$PG_HBA_BACKUP" ] && [ -f "$PG_HBA_BACKUP" ]; then
        log_info "Rollback - Restoring original pg_hba.conf..."
        PG_HBA_ORIGINAL=$(echo "$PG_HBA_BACKUP" | sed 's/\.bcas_backup$//')
        if [ -f "$PG_HBA_ORIGINAL" ]; then
            cp "$PG_HBA_BACKUP" "$PG_HBA_ORIGINAL" 2>/dev/null
            chown postgres:postgres "$PG_HBA_ORIGINAL" 2>/dev/null
            systemctl reload "$PG_SERVICE" 2>/dev/null
        fi
        rm -f "$PG_HBA_BACKUP" 2>/dev/null
    fi

    # [OFFLINE] Remove the /usr/bin links created for psql / pg_isready
    for link in $PG_LINKS_CREATED; do
        log_info "Rollback - Removing link $link..."
        rm -f "$link" 2>/dev/null
    done

    if [ "$POSTGRES_INSTALLED" = true ]; then
        log_info "Rollback - Stopping PostgreSQL service..."
        systemctl stop "$PG_SERVICE" 2>/dev/null
        systemctl disable "$PG_SERVICE" 2>/dev/null
        log_info "Rollback - Removing PostgreSQL packages..."
        # [OFFLINE] Remove exactly the packages this script installed (no network needed)
        if [ -n "$PG_NEW_PACKAGES" ]; then
            # shellcheck disable=SC2086
            $PKG "${DNF_OFFLINE_OPTS[@]}" --setopt=clean_requirements_on_remove=False remove -y -q $PG_NEW_PACKAGES 2>/dev/null \
                || rpm -e --nodeps $PG_NEW_PACKAGES 2>/dev/null
        fi
        rm -rf /var/lib/pgsql 2>/dev/null
    fi

    # [OFFLINE] Upgraded packages stay upgraded: the older versions are not on this server
    if [ -n "$PG_UPGRADED_PACKAGES" ]; then
        log_warn "Rollback - These system packages were upgraded during the install and are kept at"
        log_warn "the newer version (the old versions are not available offline): $PG_UPGRADED_PACKAGES"
    fi

    if [ "$JAVA_PROFILE_SET" = true ]; then
        log_info "Rollback - Removing JAVA_HOME from $TARGET_BASHRC..."
        # [OFFLINE] Put back the exact original .bashrc (or remove it if this script created it)
        if [ "$BASHRC_EXISTED" = true ] && [ -f "$BASHRC_BACKUP" ]; then
            cat "$BASHRC_BACKUP" > "$TARGET_BASHRC" 2>/dev/null
        elif [ "$BASHRC_EXISTED" = false ]; then
            rm -f "$TARGET_BASHRC" 2>/dev/null
        elif [ -f "$TARGET_BASHRC" ]; then
            # Use specific BCAS markers to avoid removing unrelated lines
            sed -i '/# BCAS JAVA_HOME - Added by BCAS Setup/d' "$TARGET_BASHRC" 2>/dev/null
            sed -i '/export JAVA_HOME=\/opt\/BCAS\/BCASSoftwaresDownloads\/java/d' "$TARGET_BASHRC" 2>/dev/null
            sed -i '/export PATH=\$JAVA_HOME\/bin:\$PATH/d' "$TARGET_BASHRC" 2>/dev/null
        fi
    fi

    # [OFFLINE] Java was unpacked under /opt/BCAS (removed below); only the
    # system-wide 'java' / 'javac' commands need to be unregistered here.
    if [ "$JAVA_ALTERNATIVES_SET" = true ]; then
        log_info "Rollback - Unregistering Java $JAVA_VERSION from the system 'java' command..."
        alternatives --remove java "$SOFTWARE_DIR/java/bin/java" 2>/dev/null
        alternatives --remove javac "$SOFTWARE_DIR/java/bin/javac" 2>/dev/null
    fi

    if [ "$FOLDERS_CREATED" = true ]; then
        log_info "Rollback - Removing $BCAS_ROOT directory..."
        rm -rf "$BCAS_ROOT"
    fi

    if [ "$TEMP_CREATED" = true ]; then
        log_info "Rollback - Removing temporary extraction folder..."
        rm -rf "$TEMP_DIR"
    fi

    if [ "$SOFTWARE_TEMP_CREATED" = true ]; then
        log_info "Rollback - Removing temporary software extraction folder..."
        rm -rf "$SOFTWARE_TEMP_DIR"
    fi

    echo ""
    echo "=========================================="
    echo "  ROLLBACK COMPLETED."
    echo "  All changes have been reverted."
    echo "=========================================="
    exit 1
}

# Trap interrupts (Ctrl+C) and termination signals to trigger rollback
trap rollback INT TERM

# ==============================================================================
# PRE-FLIGHT CHECKS
# ==============================================================================
START_TIME=$(date +%s)

echo ""
echo "=========================================="
echo "  BCAS Application Deployment (OFFLINE)"
echo "=========================================="
echo "  Target Root  : $BCAS_ROOT"
echo "  ZIP File     : $ZIP_FILE"
echo "  Software ZIP : $SOFTWARE_ZIP_FILE"
echo "  Date         : $(date '+%Y-%m-%d %H:%M:%S')"
echo "=========================================="
echo ""
echo "  Execution Plan:"
echo "  Phase 1 - Create folder structure, extract ZIPs, copy files"
echo "  Phase 2 - Install Java $JAVA_VERSION and PostgreSQL $PG_MAJOR (no internet needed)"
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

# [OFFLINE] Check the OS version - the software bundle is built for one RHEL version
if [ ! -f /etc/os-release ]; then
    log_error "/etc/os-release not found. Cannot detect the OS version."
    exit 1
fi
OS_ID=$(. /etc/os-release && echo "$ID")
OS_ID_LIKE=$(. /etc/os-release && echo "$ID_LIKE")
OS_VERSION_ID=$(. /etc/os-release && echo "$VERSION_ID")
OS_NAME=$(. /etc/os-release && echo "$PRETTY_NAME")
case " $OS_ID $OS_ID_LIKE " in
    *" rhel "*|*" centos "*|*" fedora "*) ;;
    *)
        log_error "This script is for RHEL-family systems (detected: $OS_NAME)."
        exit 1
        ;;
esac
OS_MAJOR="${OS_VERSION_ID%%.*}"
OS_MINOR="${OS_VERSION_ID#*.}"
[ "$OS_MINOR" = "$OS_VERSION_ID" ] && OS_MINOR=""
if [ "$(uname -m)" != "x86_64" ]; then
    log_error "The software bundle is for x86_64 servers (this server: $(uname -m))."
    exit 1
fi
log_info "Operating system: $OS_NAME (VERSION_ID=$OS_VERSION_ID)"

# Check if ZIP file exists alongside this script
if [ ! -f "$ZIP_FILE" ]; then
    log_error "ZIP file not found at: $ZIP_FILE"
    log_error "Please place 'bcas_deployables.zip' in the same folder as this script."
    exit 1
fi
log_info "Found ZIP file: $ZIP_FILE"

# [OFFLINE] Check if the software ZIP exists alongside this script
if [ ! -f "$SOFTWARE_ZIP_FILE" ]; then
    log_error "Software ZIP file not found at: $SOFTWARE_ZIP_FILE"
    log_error "Create it on Windows with bcas_build_offline_bundle_rhel.ps1 -OSVersion $OS_VERSION_ID"
    log_error "and place 'bcas_softwares_rhel.zip' in the same folder as this script."
    exit 1
fi
log_info "Found software ZIP file: $SOFTWARE_ZIP_FILE"

# [OFFLINE] Check for a ZIP extraction tool ('unzip' cannot be installed without internet)
log_info "Checking for a ZIP extraction tool..."
detect_unzip_tool
if [ -z "$UNZIP_TOOL" ]; then
    log_error "No tool to extract ZIP files found (unzip, bsdtar or python3)."
    log_error "Copy the 'unzip' RPM for this RHEL version to the server, install it with"
    log_error "'sudo rpm -ivh unzip-*.rpm' and re-run this script."
    exit 1
fi
log_info "ZIP extraction tool: $UNZIP_TOOL"

for tool in tar sha256sum; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        log_error "Required command '$tool' not found."
        exit 1
    fi
done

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
extract_zip "$ZIP_FILE" "$TEMP_DIR"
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

# --- [OFFLINE] Step 1.3: Extract and verify the software ZIP ---
log_step "Extracting and verifying software ZIP"
log_info "Creating temporary extraction folder at: $SOFTWARE_TEMP_DIR"
mkdir -p "$SOFTWARE_TEMP_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to create temporary folder: $SOFTWARE_TEMP_DIR"
    rollback
fi
SOFTWARE_TEMP_CREATED=true

log_info "Extracting bcas_softwares_rhel.zip (this can take a minute)..."
extract_zip "$SOFTWARE_ZIP_FILE" "$SOFTWARE_TEMP_DIR"
if [ $? -ne 0 ] || [ ! -f "$SOFTWARE_BUNDLE_DIR/manifest.txt" ]; then
    log_error "Failed to extract bcas_softwares_rhel.zip, or it is not a BCAS software bundle."
    rollback
fi

BUNDLE_OS=$(manifest_value TARGET_OS)
BUNDLE_VERSION=$(manifest_value TARGET_VERSION)
BUNDLE_JAVA_VERSION=$(manifest_value JAVA_VERSION)
BUNDLE_JAVA_RELEASE=$(manifest_value JAVA_RELEASE)
BUNDLE_JAVA_ARCHIVE=$(manifest_value JAVA_ARCHIVE)
BUNDLE_PG_MAJOR=$(manifest_value PG_MAJOR)
BUNDLE_PG_VERSION=$(manifest_value PG_VERSION)
BUNDLE_REPO_DIR=$(manifest_value PG_REPO_DIR)
log_info "Bundle built for : $BUNDLE_OS $BUNDLE_VERSION"
log_info "Bundle Java      : $BUNDLE_JAVA_RELEASE"
log_info "Bundle PostgreSQL: $BUNDLE_PG_VERSION"

if [ "$BUNDLE_OS" != "rhel" ]; then
    log_error "bcas_softwares_rhel.zip was built for '$BUNDLE_OS', not for RHEL."
    log_error "Rebuild it with: bcas_build_offline_bundle_rhel.ps1 -OSVersion $OS_VERSION_ID"
    rollback
fi
BUNDLE_MAJOR="${BUNDLE_VERSION%%.*}"
BUNDLE_MINOR="${BUNDLE_VERSION#*.}"
if [ "$BUNDLE_MAJOR" != "$OS_MAJOR" ]; then
    log_error "bcas_softwares_rhel.zip was built for RHEL $BUNDLE_VERSION, but this server is $OS_VERSION_ID."
    log_error "Rebuild it with: bcas_build_offline_bundle_rhel.ps1 -OSVersion $OS_VERSION_ID"
    rollback
fi
# Packages built for a newer minor release may need newer system libraries
if [ -n "$OS_MINOR" ] && [ "$BUNDLE_MINOR" -gt "$OS_MINOR" ] 2>/dev/null; then
    log_error "bcas_softwares_rhel.zip was built for RHEL $BUNDLE_VERSION, which is newer than this server ($OS_VERSION_ID)."
    log_error "Rebuild it with: bcas_build_offline_bundle_rhel.ps1 -OSVersion $OS_VERSION_ID"
    rollback
fi
if [ "$BUNDLE_JAVA_VERSION" != "$JAVA_VERSION" ] || [ "$BUNDLE_PG_MAJOR" != "$PG_MAJOR" ]; then
    log_error "bcas_softwares_rhel.zip contains Java $BUNDLE_JAVA_VERSION / PostgreSQL $BUNDLE_PG_MAJOR,"
    log_error "but Java $JAVA_VERSION / PostgreSQL $PG_MAJOR is required."
    rollback
fi

log_info "Verifying SHA256 checksums of all bundled files..."
(cd "$SOFTWARE_BUNDLE_DIR" && sha256sum -c --quiet SHA256SUMS)
if [ $? -ne 0 ]; then
    log_error "Checksum verification failed - bcas_softwares_rhel.zip is damaged. Copy it to the server again."
    rollback
fi
if [ ! -f "$SOFTWARE_BUNDLE_DIR/$BUNDLE_JAVA_ARCHIVE" ] || [ ! -f "$SOFTWARE_BUNDLE_DIR/$BUNDLE_REPO_DIR/repodata/repomd.xml" ]; then
    log_error "bcas_softwares_rhel.zip is incomplete (Java archive or PostgreSQL repository missing)."
    rollback
fi
log_done "Software ZIP extracted and verified."

# --- Step 1.4: Create folder structure ---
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

# --- Step 1.5: Copy files to their target directories ---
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

# [OFFLINE] Copy the Java archive and the PostgreSQL package repository to BCASSoftwaresDownloads
log_info "Copying software packages to $SOFTWARE_DIR..."
JAVA_ARCHIVE_FILE="$SOFTWARE_DIR/$(basename "$BUNDLE_JAVA_ARCHIVE")"
cp "$SOFTWARE_BUNDLE_DIR/$BUNDLE_JAVA_ARCHIVE" "$JAVA_ARCHIVE_FILE"
if [ $? -ne 0 ]; then
    log_error "Failed to copy the Java archive to $SOFTWARE_DIR."
    rollback
fi
log_info "Copied $(basename "$JAVA_ARCHIVE_FILE") --> $SOFTWARE_DIR/"
cp -r "$SOFTWARE_BUNDLE_DIR/$BUNDLE_REPO_DIR" "$OFFLINE_REPO_DIR"
if [ $? -ne 0 ]; then
    log_error "Failed to copy the PostgreSQL packages to $OFFLINE_REPO_DIR."
    rollback
fi
cp "$SOFTWARE_BUNDLE_DIR/manifest.txt" "$SOFTWARE_DIR/bcas_softwares_manifest.txt"
log_info "Copied PostgreSQL package repository --> $OFFLINE_REPO_DIR/"

FILES_COPIED=true

# Set permissions on all directories
chmod 777 "$BCAS_ROOT"
chmod 777 "$SOFTWARE_DIR"
chmod 777 "$DEPLOY_DIR"
chmod 777 "$DB_SCRIPTS_DIR"

log_done "All files copied and permissions set."

# --- Step 1.6: Clean up temporary folders ---
log_step "Cleaning up temporary extraction folders"
rm -rf "$TEMP_DIR"
TEMP_CREATED=false
rm -rf "$SOFTWARE_TEMP_DIR"
SOFTWARE_TEMP_CREATED=false
log_done "Temporary folders removed."

log_done "PHASE 1 COMPLETED - Folder structure ready and files deployed."

# ==============================================================================
# PHASE 2: INSTALL JAVA AND POSTGRESQL
# ==============================================================================
log_phase "PHASE 2: Installing Java $JAVA_VERSION and PostgreSQL $PG_MAJOR"

# --- Step 2.1: Prepare the offline package repository ---
log_step "Preparing offline package repository"
# [OFFLINE] dnf only uses the local repository copied from bcas_softwares_rhel.zip: the
# system repositories (unreachable without internet) and dnf plugins such as
# subscription-manager are left out for these commands. Nothing in /etc is changed.
mkdir -p "$OFFLINE_REPOS_D"
cat > "$OFFLINE_REPOS_D/bcas-offline.repo" <<REPOEOF
[bcas-offline]
name=BCAS offline packages (PostgreSQL $PG_MAJOR)
baseurl=file://$OFFLINE_REPO_DIR
enabled=1
gpgcheck=0
module_hotfixes=1
REPOEOF
DNF_OFFLINE_OPTS=(--noplugins --setopt=reposdir="$OFFLINE_REPOS_D" --setopt=install_weak_deps=False)

$PKG "${DNF_OFFLINE_OPTS[@]}" makecache
if [ $? -ne 0 ]; then
    log_error "Failed to read the offline package repository at $OFFLINE_REPO_DIR."
    rollback
fi
log_done "Offline package repository ready."

# --- Step 2.2: Install Java ---
log_step "Installing Java $JAVA_VERSION"

# [OFFLINE] Java is unpacked from the bundled archive into BCASSoftwaresDownloads
JDK_DIR_NAME=$(tar -tzf "$JAVA_ARCHIVE_FILE" 2>/dev/null | head -n 1 | cut -d/ -f1)
if [ -z "$JDK_DIR_NAME" ]; then
    log_error "Could not read the Java archive $JAVA_ARCHIVE_FILE."
    rollback
fi
log_info "Unpacking $(basename "$JAVA_ARCHIVE_FILE") into $SOFTWARE_DIR..."
tar -xzf "$JAVA_ARCHIVE_FILE" -C "$SOFTWARE_DIR"
if [ $? -ne 0 ] || [ ! -x "$SOFTWARE_DIR/$JDK_DIR_NAME/bin/java" ]; then
    log_error "Failed to unpack Java $JAVA_VERSION."
    rollback
fi
JAVA_INSTALLED=true
log_done "Java $JAVA_VERSION ($BUNDLE_JAVA_RELEASE) installed."

# Find the actual Java installation path
JAVA_SYSTEM_PATH="$SOFTWARE_DIR/$JDK_DIR_NAME"
log_info "Java is installed at: $JAVA_SYSTEM_PATH"

# Create a symlink in BCASSoftwaresDownloads pointing to Java installation
log_info "Creating symlink in BCASSoftwaresDownloads..."
ln -sfn "$JAVA_SYSTEM_PATH" "$SOFTWARE_DIR/java"
log_info "Symlink created: $SOFTWARE_DIR/java --> $JAVA_SYSTEM_PATH"

JAVA_HOME_VALUE="$SOFTWARE_DIR/java"

# [OFFLINE] Make 'java' / 'javac' available system-wide, like the java-21-openjdk package does.
# keytool, rmiregistry and /usr/lib/jvm/jre are registered with it (as the RPM does), so they
# keep working when an older Java (for example 1.8) was the system default before.
log_info "Registering Java $JAVA_VERSION as the system 'java' command (alternatives)..."
if [ -e /etc/alternatives/java ]; then
    log_info "Current system java: $(readlink -f /etc/alternatives/java) (it stays installed)"
fi
JAVA_ALTERNATIVES_SET=true
alternatives --install /usr/bin/java java "$JAVA_HOME_VALUE/bin/java" 2100 \
        --slave /usr/lib/jvm/jre jre "$JAVA_HOME_VALUE" \
        --slave /usr/bin/keytool keytool "$JAVA_HOME_VALUE/bin/keytool" \
        --slave /usr/bin/rmiregistry rmiregistry "$JAVA_HOME_VALUE/bin/rmiregistry" \
    && alternatives --set java "$JAVA_HOME_VALUE/bin/java" \
    && alternatives --install /usr/bin/javac javac "$JAVA_HOME_VALUE/bin/javac" 2100 \
    && alternatives --set javac "$JAVA_HOME_VALUE/bin/javac"
if [ $? -ne 0 ]; then
    log_error "Failed to register Java $JAVA_VERSION with alternatives."
    rollback
fi

# --- Step 2.3: Configure JAVA_HOME in the logged-in user's .bashrc ---
log_step "Configuring JAVA_HOME environment variable"

log_info "JAVA_HOME will be set to: $JAVA_HOME_VALUE"
log_info "Writing JAVA_HOME to $TARGET_BASHRC (user: $TARGET_USER)"

if [ -z "$TARGET_HOME" ] || [ ! -d "$TARGET_HOME" ]; then
    log_error "Home directory of user '$TARGET_USER' not found."
    rollback
fi

# [OFFLINE] Keep a copy of .bashrc so that a rollback can restore it exactly
if [ -f "$TARGET_BASHRC" ]; then
    BASHRC_EXISTED=true
    cp -p "$TARGET_BASHRC" "$BASHRC_BACKUP"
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
log_step "Installing PostgreSQL $PG_MAJOR"

# [OFFLINE] Install from the offline repository and remember exactly which packages
# were added, so that a rollback removes those and nothing else.
if rpm -q "postgresql${PG_MAJOR}-server" >/dev/null 2>&1; then
    log_info "PostgreSQL $PG_MAJOR is already installed. Checking that all its packages are present..."
fi
PACKAGES_BEFORE_FILE="$SOFTWARE_DIR/.bcas_packages_before"
list_installed_packages > "$PACKAGES_BEFORE_FILE"

log_info "Running: $PKG install $PG_PACKAGES  (from the offline repository)"
# shellcheck disable=SC2086
$PKG "${DNF_OFFLINE_OPTS[@]}" install -y $PG_PACKAGES
PKG_RESULT=$?

PG_NEW_PACKAGES=$(changed_packages new "$PACKAGES_BEFORE_FILE")
PG_UPGRADED_PACKAGES=$(changed_packages upgraded "$PACKAGES_BEFORE_FILE")
if [ -n "$PG_NEW_PACKAGES" ]; then
    POSTGRES_INSTALLED=true
    echo "$PG_NEW_PACKAGES" | tr ' ' '\n' > "$SOFTWARE_DIR/bcas_installed_packages.txt"
    log_info "Installed $(echo "$PG_NEW_PACKAGES" | wc -w) packages (list saved to $SOFTWARE_DIR/bcas_installed_packages.txt)."
fi
if [ -n "$PG_UPGRADED_PACKAGES" ]; then
    log_warn "These installed system packages were upgraded to the newer versions PostgreSQL needs:"
    log_warn "  $PG_UPGRADED_PACKAGES"
fi
rm -f "$PACKAGES_BEFORE_FILE"

if [ $PKG_RESULT -ne 0 ]; then
    log_error "Failed to install PostgreSQL."
    log_error "If packages are reported missing, the server lacks a base OS package - rebuild"
    log_error "bcas_softwares_rhel.zip with -OSVersion $OS_VERSION_ID or install that package from the RHEL ISO."
    rollback
fi

# Create a symlink in BCASSoftwaresDownloads for PostgreSQL
# [OFFLINE] PGDG packages live in /usr/pgsql-16 (pg_config is only in the -devel package)
if [ -d "$PG_HOME" ]; then
    ln -sfn "$PG_HOME" "$SOFTWARE_DIR/postgresql"
    log_info "Symlink created: $SOFTWARE_DIR/postgresql --> $PG_HOME"
fi

# [OFFLINE] Make sure 'psql' and 'pg_isready' (used by bcas_start.sh) are on the PATH
for tool in psql pg_isready; do
    if ! command -v "$tool" >/dev/null 2>&1 && [ -x "$PG_HOME/bin/$tool" ]; then
        ln -s "$PG_HOME/bin/$tool" "/usr/bin/$tool"
        PG_LINKS_CREATED="$PG_LINKS_CREATED /usr/bin/$tool"
        log_info "Link created: /usr/bin/$tool --> $PG_HOME/bin/$tool"
    fi
done

log_info "Verifying PostgreSQL installation..."
PG_VER=$("$PSQL" --version 2>&1 | head -n 1)
log_info "PostgreSQL version: $PG_VER"
log_done "PostgreSQL installed."

# --- Step 2.5: Start PostgreSQL service ---
log_step "Starting PostgreSQL service"

# [RHEL] On RHEL the database cluster is not created automatically on install
if [ ! -f "$PG_DATA_DIR/PG_VERSION" ]; then
    log_info "Initialising PostgreSQL data directory..."
    # [OFFLINE] PGDG setup command instead of 'postgresql-setup --initdb'
    "$PG_HOME/bin/postgresql-${PG_MAJOR}-setup" initdb
    if [ $? -ne 0 ]; then
        log_error "Failed to initialise PostgreSQL data directory."
        rollback
    fi
fi

systemctl enable "$PG_SERVICE"
systemctl start "$PG_SERVICE"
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
PG_HBA_FILE=$(sudo -u postgres "$PSQL" -t -A -c "SHOW hba_file;" 2>/dev/null | xargs)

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
systemctl reload "$PG_SERVICE"
sleep 1
log_done "PostgreSQL authentication configured for BCAS."

# --- Step 2.7: Create database user, database, and schema ---
log_step "Setting up database"

log_info "Creating database user '$DB_USER'..."
sudo -u postgres "$PSQL" -c "CREATE ROLE $DB_USER WITH LOGIN PASSWORD '$DB_PASS';" 2>/dev/null
if [ $? -ne 0 ]; then
    log_warn "User '$DB_USER' may already exist. Updating password..."
    sudo -u postgres "$PSQL" -c "ALTER ROLE $DB_USER WITH LOGIN PASSWORD '$DB_PASS';" 2>/dev/null
fi
log_info "Database user '$DB_USER' is ready."

log_info "Creating database '$DB_NAME' owned by '$DB_USER'..."
sudo -u postgres "$PSQL" -c "CREATE DATABASE $DB_NAME OWNER $DB_USER;" 2>/dev/null
if [ $? -ne 0 ]; then
    # Check if DB already exists
    DB_EXISTS=$(sudo -u postgres "$PSQL" -t -A -c "SELECT 1 FROM pg_database WHERE datname='$DB_NAME';" 2>/dev/null | xargs)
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
sudo -u postgres "$PSQL" -d "$DB_NAME" -c "CREATE SCHEMA IF NOT EXISTS $DB_SCHEMA AUTHORIZATION $DB_USER;"
if [ $? -ne 0 ]; then
    log_error "Failed to create schema '$DB_SCHEMA'."
    rollback
fi
log_info "Schema '$DB_SCHEMA' created."

log_info "Granting privileges to user '$DB_USER' on schema '$DB_SCHEMA'..."
sudo -u postgres "$PSQL" -d "$DB_NAME" -c "GRANT ALL PRIVILEGES ON SCHEMA $DB_SCHEMA TO $DB_USER;"
sudo -u postgres "$PSQL" -d "$DB_NAME" -c "GRANT ALL PRIVILEGES ON DATABASE $DB_NAME TO $DB_USER;"
sudo -u postgres "$PSQL" -d "$DB_NAME" -c "ALTER DEFAULT PRIVILEGES IN SCHEMA $DB_SCHEMA GRANT ALL ON TABLES TO $DB_USER;"
sudo -u postgres "$PSQL" -d "$DB_NAME" -c "ALTER DEFAULT PRIVILEGES IN SCHEMA $DB_SCHEMA GRANT ALL ON SEQUENCES TO $DB_USER;"

# Set default search_path for the admin user to use the bcas schema
log_info "Setting default search_path for user '$DB_USER' to '$DB_SCHEMA'..."
sudo -u postgres "$PSQL" -d "$DB_NAME" -c "ALTER ROLE $DB_USER SET search_path TO $DB_SCHEMA, public;"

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
    PGPASSWORD="$DB_PASS" "$PSQL" -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 2>&1
SQL_RESULT=$?

if [ $SQL_RESULT -ne 0 ]; then
    log_error "Failed to execute BCAS_DBScripts.sql."
    rollback
fi
log_done "BCAS_DBScripts.sql executed successfully."

# --- Step 3.2: Execute KeyInsertScript.sql ---
log_step "Executing KeyInsertScript.sql"
log_info "This script inserts encryption key records..."

log_info "Running SQL against database '$DB_NAME' with schema '$DB_SCHEMA'..."
(echo "SET search_path TO $DB_SCHEMA, public;" && cat "$DB_SCRIPTS_DIR/KeyInsertScript.sql") | \
    PGPASSWORD="$DB_PASS" "$PSQL" -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 2>&1
SQL_RESULT=$?

if [ $SQL_RESULT -ne 0 ]; then
    log_error "Failed to execute KeyInsertScript.sql."
    rollback
fi
log_done "KeyInsertScript.sql executed successfully."

# --- Step 3.3: Execute outboxKeyAddtion.sql ---
log_step "Executing outboxKeyAddtion.sql"
log_info "This script sets up outbox key additions..."

log_info "Running SQL against database '$DB_NAME' with schema '$DB_SCHEMA'..."
(echo "SET search_path TO $DB_SCHEMA, public;" && cat "$DB_SCRIPTS_DIR/outboxKeyAddtion.sql") | \
    PGPASSWORD="$DB_PASS" "$PSQL" -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 2>&1
SQL_RESULT=$?

if [ $SQL_RESULT -ne 0 ]; then
    log_error "Failed to execute outboxKeyAddtion.sql."
    rollback
fi
log_done "outboxKeyAddtion.sql executed successfully."

log_done "PHASE 3 COMPLETED - All database scripts executed."

# ==============================================================================
# DEPLOYMENT COMPLETE
# ==============================================================================
END_TIME=$(date +%s)
ELAPSED=$((END_TIME - START_TIME))
ELAPSED_MIN=$((ELAPSED / 60))
ELAPSED_SEC=$((ELAPSED % 60))

echo ""
echo "=========================================="
echo "  BCAS DEPLOYMENT COMPLETED SUCCESSFULLY"
echo "=========================================="
echo ""
echo "  Summary"
echo "  -------"
echo "  Root Directory    : $BCAS_ROOT"
echo "  Deploy Directory  : $DEPLOY_DIR"
echo "  DB Scripts        : $DB_SCRIPTS_DIR"
echo "  Software Folder   : $SOFTWARE_DIR"
echo ""
echo "  Java Home         : $JAVA_HOME_VALUE"
echo "  Java Version      : $JAVA_VER"
echo "  PostgreSQL        : $PG_VER"
echo "  PostgreSQL Service: $PG_SERVICE"
echo ""
echo "  Database Name     : $DB_NAME"
echo "  Database Schema   : $DB_SCHEMA"
echo "  Database User     : $DB_USER"
echo "  Database Password : $DB_PASS"
echo ""
echo "  Folder Structure:"
echo "  $BCAS_ROOT/"
echo "  |-- BCASSoftwaresDownloads/"
echo "  |   |-- java --> $JAVA_SYSTEM_PATH"
echo "  |   |-- postgresql --> $PG_HOME"
echo "  |   |-- postgresql-repo/  (offline packages)"
echo "  |-- BCASDeploy/"
echo "  |   |-- bcas.jar"
echo "  |   |-- application.properties"
echo "  |   |-- Deploy.sh"
echo "  |-- DBScripts/"
echo "      |-- BCAS_DBScripts.sql"
echo "      |-- KeyInsertScript.sql"
echo "      |-- outboxKeyAddtion.sql"
echo ""
echo "  Total time: ${ELAPSED_MIN}m ${ELAPSED_SEC}s"
echo ""
echo "  JAVA_HOME was added to $TARGET_BASHRC"
echo "  Load it in this terminal with:  source ~/.bashrc"
echo "  (new terminals load it automatically)"
echo ""
echo "  The application is ready to run."
echo "  To start, execute:"
echo "    cd $DEPLOY_DIR && sudo bash Deploy.sh"
echo ""
echo "=========================================="

# [OFFLINE] The .bashrc copy is only needed for a rollback
rm -f "$BASHRC_BACKUP"

# Disable trap on successful completion
trap - INT TERM
exit 0
