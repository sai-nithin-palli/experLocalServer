<#
==============================================================================
 BCAS Offline Software Bundle Builder - RHEL  (run on WINDOWS, needs internet)
==============================================================================

 Usage:
   1. Open PowerShell in the folder that contains this script.
   2. Run (you are asked for the server's OS version):
        powershell -ExecutionPolicy Bypass -File .\bcas_build_offline_bundle_rhel.ps1
      or pass the version directly:
        powershell -ExecutionPolicy Bypass -File .\bcas_build_offline_bundle_rhel.ps1 -OSVersion 8.10

   -OSVersion must be the VERSION_ID of the RHEL server. On the server run:
        grep VERSION_ID /etc/os-release
   Works for RHEL and compatible systems (Rocky Linux, AlmaLinux, Oracle Linux) 8, 9, 10.

 What this script does:
   Phase 1 - Checks the input and prepares a build folder
   Phase 2 - Downloads Java 21 (Eclipse Temurin JDK for Linux x64)
   Phase 3 - Downloads PostgreSQL 16 (official PGDG packages) together with every
             Linux package it depends on (dependencies from Rocky Linux, which is binary compatible with RHEL), and turns them into a
             local package repository that the server can install from without internet
   Phase 4 - Writes a manifest + SHA256 checksums and creates 'bcas_softwares_rhel.zip'

 If any step fails, ALL changes are rolled back automatically (the build folder and
 any half-written ZIP are removed, and an older 'bcas_softwares_rhel.zip' is restored).

 Output ZIP structure:
   bcas_softwares_rhel.zip
   `-- bcas_softwares/
       |-- manifest.txt            target OS, Java and PostgreSQL versions
       |-- SHA256SUMS              checksum of every file in the bundle
       |-- packages.txt            list of bundled Linux packages
       |-- java/OpenJDK21U-jdk_x64_linux_hotspot_<version>.tar.gz
       `-- postgresql/repo/        offline package repository (Packages/*.rpm + repodata/)

 Copy to ONE folder on the RHEL server and run the setup script with sudo:
   bcas_deployables.zip
   bcas_softwares_rhel.zip
   bcas_setup_rhel_offline.sh

==============================================================================
#>
[CmdletBinding()]
param(
    [string]$OSVersion,
    [string]$OutputDir
)

$ErrorActionPreference = 'Stop'
$ProgressPreference    = 'SilentlyContinue'   # the progress bar makes downloads very slow in Windows PowerShell 5.1

# ==========================
# CONFIGURATION
# ==========================
# Same versions as bcas_setup.sh / bcas_setup_rhel.sh
$JAVA_VERSION = '21'
$PG_MAJOR     = '16'

$TargetOS     = 'rhel'
$BUNDLE_NAME  = 'bcas_softwares'          # folder inside the ZIP
$BUILD_NAME   = 'bcas_softwares_rhel'
$ZIP_NAME     = "$BUILD_NAME.zip"
$SETUP_SCRIPT = 'bcas_setup_rhel_offline.sh'

$ADOPTIUM_API  = "https://api.adoptium.net/v3/assets/latest/$JAVA_VERSION/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse"
$PGDG_YUM_BASE = "https://download.postgresql.org/pub/repos/yum/$PG_MAJOR/redhat"
# RHEL dependency packages are taken from Rocky Linux (binary compatible with RHEL)
$ROCKY_PUB     = 'https://dl.rockylinux.org/pub/rocky'
$ROCKY_VAULT   = 'https://dl.rockylinux.org/vault/rocky'

$SUPPORTED_RHEL_MAJORS = @('8', '9', '10')

# PostgreSQL packages to install (everything they need is resolved automatically)
$PG_ROOT_PACKAGES = @("postgresql$PG_MAJOR", "postgresql$PG_MAJOR-libs", "postgresql$PG_MAJOR-server", "postgresql$PG_MAJOR-contrib")

# Packages that are present on every RHEL system (dnf, rpm and systemd cannot run
# without them). They are not bundled, which keeps the ZIP small.
$RPM_ASSUME_INSTALLED = @(
    'glibc', 'glibc-common', 'glibc-minimal-langpack', 'glibc-all-langpacks', 'glibc-langpack-*',
    'bash', 'coreutils', 'coreutils-single', 'coreutils-common', 'filesystem', 'setup', 'basesystem',
    'systemd', 'systemd-libs', 'systemd-pam', 'systemd-udev', 'kernel*', 'selinux-policy*',
    'python3', 'python3-libs', 'platform-python', 'rpm', 'rpm-libs', 'dnf', 'yum',
    'util-linux', 'util-linux-core', 'shadow-utils', 'openssl-libs', 'zlib', 'zlib-ng-compat',
    'pam', 'libselinux', 'crypto-policies', 'ca-certificates', 'tzdata'
)
# glibc must be upgraded together with the language pack the server has installed;
# servers have one of these two, so both are bundled whenever glibc is.
$RPM_GLIBC_LANGPACKS = @('glibc-minimal-langpack', 'glibc-langpack-en')

# Exception: when a package needs a specific (minimum) version of one of these, it is
# bundled, so that an older copy on the server can be upgraded offline.

# ==========================
# ROLLBACK TRACKING FLAGS
# ==========================
$script:BUILD_DIR_CREATED = $false
$script:ZIP_BACKED_UP     = $false
$script:SUCCESS           = $false
$script:BUILD_DIR   = $null
$script:ZIP_PATH    = $null
$script:ZIP_PARTIAL = $null
$script:ZIP_BACKUP  = $null

# ==========================
# LOGGING FUNCTIONS
# ==========================
function Write-Phase([string]$Text) {
    Write-Host ''
    Write-Host '=========================================='
    Write-Host "  $Text"
    Write-Host '=========================================='
}

function Write-Step([string]$Text) {
    Write-Host ''
    Write-Host '------------------------------------------'
    Write-Host "  STEP: $Text"
    Write-Host '------------------------------------------'
}

function Write-Info([string]$Text) { Write-Host "[INFO]    $Text" }
function Write-Done([string]$Text) { Write-Host "[DONE]    $Text" -ForegroundColor Green }
function Write-Warn([string]$Text) { Write-Host "[WARNING] $Text" -ForegroundColor Yellow }
function Write-Err([string]$Text)  { Write-Host "[ERROR]   $Text" -ForegroundColor Red }

# ==========================
# ROLLBACK FUNCTION
# ==========================
function Invoke-Rollback {
    Write-Host ''
    Write-Host '=========================================='
    Write-Host '  ROLLBACK: Something went wrong.'
    Write-Host '  Reverting all changes made so far...'
    Write-Host '=========================================='

    if ($script:ZIP_PARTIAL -and (Test-Path -LiteralPath $script:ZIP_PARTIAL)) {
        Write-Info "Rollback - Removing half-written $script:ZIP_PARTIAL..."
        Remove-Item -LiteralPath $script:ZIP_PARTIAL -Force -ErrorAction SilentlyContinue
    }

    if ($script:ZIP_BACKED_UP -and (Test-Path -LiteralPath $script:ZIP_BACKUP)) {
        Write-Info "Rollback - Restoring the previous $ZIP_NAME..."
        if (Test-Path -LiteralPath $script:ZIP_PATH) {
            Remove-Item -LiteralPath $script:ZIP_PATH -Force -ErrorAction SilentlyContinue
        }
        Move-Item -LiteralPath $script:ZIP_BACKUP -Destination $script:ZIP_PATH -Force -ErrorAction SilentlyContinue
    }

    if ($script:BUILD_DIR_CREATED -and (Test-Path -LiteralPath $script:BUILD_DIR)) {
        Write-Info "Rollback - Removing build folder $script:BUILD_DIR..."
        Remove-Item -LiteralPath $script:BUILD_DIR -Recurse -Force -ErrorAction SilentlyContinue
    }

    Write-Host ''
    Write-Host '=========================================='
    Write-Host '  ROLLBACK COMPLETED.'
    Write-Host '  All changes have been reverted.'
    Write-Host '=========================================='
}

# ==========================
# HELPER FUNCTIONS
# ==========================
function New-StringDictionary { return New-Object 'System.Collections.Generic.Dictionary[string,object]' ([StringComparer]::Ordinal) }
function New-StringSet        { return New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal) }

function Get-DictValue($Dict, [string]$Key) {
    $value = $null
    if ($Dict.TryGetValue($Key, [ref]$value)) { return $value }
    return $null
}

function Add-ToListDict($Dict, [string]$Key, $Item) {
    $list = $null
    if (-not $Dict.TryGetValue($Key, [ref]$list)) {
        $list = New-Object 'System.Collections.Generic.List[object]'
        $Dict[$Key] = $list
    }
    $list.Add($Item)
}

function New-WebClient {
    $wc = New-Object System.Net.WebClient
    $wc.Headers['User-Agent'] = 'BCAS-Offline-Bundle-Builder'
    if ($wc.Proxy) { $wc.Proxy.Credentials = [System.Net.CredentialCache]::DefaultNetworkCredentials }
    return $wc
}

# Download a URL into memory (with retries)
function Get-UrlBytes([string]$Url) {
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        $wc = New-WebClient
        try {
            return ,$wc.DownloadData($Url)
        } catch {
            if ($attempt -eq 3) { throw "Download failed: $Url ($($_.Exception.Message))" }
            Write-Warn "Download failed (attempt $attempt of 3), retrying: $Url"
            Start-Sleep -Seconds (3 * $attempt)
        } finally {
            $wc.Dispose()
        }
    }
}

function Get-UrlText([string]$Url) {
    return [Text.Encoding]::UTF8.GetString((Get-UrlBytes $Url))
}

# Returns $true when the URL exists (HTTP 200)
function Test-Url([string]$Url) {
    try {
        $request = [System.Net.WebRequest]::Create($Url)
        $request.Method = 'HEAD'
        $request.Timeout = 30000
        if ($request.Proxy) { $request.Proxy.Credentials = [System.Net.CredentialCache]::DefaultNetworkCredentials }
        $response = $request.GetResponse()
        $response.Close()
        return $true
    } catch {
        return $false
    }
}

function Get-FileHashHex([string]$Path, [string]$Algorithm = 'SHA256') {
    return (Get-FileHash -LiteralPath $Path -Algorithm $Algorithm).Hash.ToLowerInvariant()
}

function Get-BytesSha256([byte[]]$Bytes) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($sha.ComputeHash($Bytes)) -replace '-', '').ToLowerInvariant() }
    finally { $sha.Dispose() }
}

# Download a URL to a file and verify its checksum (with retries)
function Save-Url([string]$Url, [string]$Destination, [string]$ExpectedHash, [string]$Algorithm = 'SHA256') {
    $tmp = "$Destination.download"
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        $wc = New-WebClient
        try {
            $wc.DownloadFile($Url, $tmp)
            if ($ExpectedHash) {
                $actual = Get-FileHashHex $tmp $Algorithm
                if ($actual -ne $ExpectedHash.ToLowerInvariant()) {
                    throw "checksum mismatch (expected $ExpectedHash, got $actual)"
                }
            }
            Move-Item -LiteralPath $tmp -Destination $Destination -Force
            return
        } catch {
            Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
            if ($attempt -eq 3) { throw "Download failed: $Url ($($_.Exception.Message))" }
            Write-Warn "Download failed (attempt $attempt of 3), retrying: $Url"
            Start-Sleep -Seconds (3 * $attempt)
        } finally {
            $wc.Dispose()
        }
    }
}

function ConvertFrom-GzipBytes([byte[]]$Bytes) {
    $in = New-Object System.IO.MemoryStream(, $Bytes)
    $gz = New-Object System.IO.Compression.GZipStream($in, [System.IO.Compression.CompressionMode]::Decompress)
    $reader = New-Object System.IO.StreamReader($gz, [Text.Encoding]::UTF8)
    try { return $reader.ReadToEnd() }
    finally { $reader.Dispose(); $gz.Dispose(); $in.Dispose() }
}

function ConvertTo-GzipBytes([byte[]]$Bytes) {
    $out = New-Object System.IO.MemoryStream
    $gz = New-Object System.IO.Compression.GZipStream($out, [System.IO.Compression.CompressionMode]::Compress)
    $gz.Write($Bytes, 0, $Bytes.Length)
    $gz.Dispose()
    $result = $out.ToArray()
    $out.Dispose()
    return ,$result
}

# Files read on Linux must be UTF-8 without BOM and use LF line endings
function Write-UnixTextFile([string]$Path, [string]$Text) {
    $Text = $Text -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}

function Format-Size([double]$Bytes) {
    if ($Bytes -ge 1GB) { return '{0:N2} GB' -f ($Bytes / 1GB) }
    if ($Bytes -ge 1MB) { return '{0:N1} MB' -f ($Bytes / 1MB) }
    return '{0:N0} KB' -f ($Bytes / 1KB)
}

# ------------------------------------------------------------------------------
# Version comparison (same rules as rpm's rpmvercmp)
# ------------------------------------------------------------------------------
function Compare-RpmVersionPart([string]$A, [string]$B) {
    if ($A -ceq $B) { return 0 }
    $i = 0; $j = 0
    while ($true) {
        while ($i -lt $A.Length -and -not [char]::IsLetterOrDigit($A[$i]) -and $A[$i] -ne '~' -and $A[$i] -ne '^') { $i++ }
        while ($j -lt $B.Length -and -not [char]::IsLetterOrDigit($B[$j]) -and $B[$j] -ne '~' -and $B[$j] -ne '^') { $j++ }

        $aTilde = ($i -lt $A.Length -and $A[$i] -eq '~'); $bTilde = ($j -lt $B.Length -and $B[$j] -eq '~')
        if ($aTilde -or $bTilde) {
            if (-not $aTilde) { return 1 }
            if (-not $bTilde) { return -1 }
            $i++; $j++; continue
        }
        $aCaret = ($i -lt $A.Length -and $A[$i] -eq '^'); $bCaret = ($j -lt $B.Length -and $B[$j] -eq '^')
        if ($aCaret -or $bCaret) {
            if ($i -ge $A.Length) { return -1 }
            if ($j -ge $B.Length) { return 1 }
            if (-not $aCaret) { return 1 }
            if (-not $bCaret) { return -1 }
            $i++; $j++; continue
        }
        if ($i -ge $A.Length -or $j -ge $B.Length) { break }

        $si = $i; $sj = $j
        $isNum = [char]::IsDigit($A[$i])
        if ($isNum) {
            while ($i -lt $A.Length -and [char]::IsDigit($A[$i])) { $i++ }
            while ($j -lt $B.Length -and [char]::IsDigit($B[$j])) { $j++ }
        } else {
            while ($i -lt $A.Length -and [char]::IsLetter($A[$i])) { $i++ }
            while ($j -lt $B.Length -and [char]::IsLetter($B[$j])) { $j++ }
        }
        $segA = $A.Substring($si, $i - $si)
        $segB = $B.Substring($sj, $j - $sj)
        if ($segB.Length -eq 0) { if ($isNum) { return 1 } else { return -1 } }
        if ($isNum) {
            $segA = $segA.TrimStart('0'); $segB = $segB.TrimStart('0')
            if ($segA.Length -ne $segB.Length) { if ($segA.Length -gt $segB.Length) { return 1 } else { return -1 } }
        }
        $cmp = [string]::CompareOrdinal($segA, $segB)
        if ($cmp -ne 0) { if ($cmp -gt 0) { return 1 } else { return -1 } }
    }
    if ($i -ge $A.Length -and $j -ge $B.Length) { return 0 }
    if ($i -ge $A.Length) { return -1 }
    return 1
}

function Compare-RpmEvr($P1, $P2) {
    $e1 = 0; $e2 = 0
    [void][int]::TryParse([string]$P1.Epoch, [ref]$e1)
    [void][int]::TryParse([string]$P2.Epoch, [ref]$e2)
    if ($e1 -ne $e2) { if ($e1 -gt $e2) { return 1 } else { return -1 } }
    $c = Compare-RpmVersionPart $P1.Ver $P2.Ver
    if ($c -ne 0) { return $c }
    return Compare-RpmVersionPart $P1.Rel $P2.Rel
}

# ------------------------------------------------------------------------------
# Repository metadata (repodata/primary.xml.gz) handling
# ------------------------------------------------------------------------------
$RPM_NS_COMMON = 'http://linux.duke.edu/metadata/common'
$RPM_NS_RPM    = 'http://linux.duke.edu/metadata/rpm'

function Get-RpmPrimaryXml($Repo) {
    $repomd = [xml](Get-UrlText "$($Repo.Base)/repodata/repomd.xml")
    $primary = $repomd.repomd.data | Where-Object { $_.type -eq 'primary' } | Select-Object -First 1
    if (-not $primary) { throw "No primary metadata in $($Repo.Base)/repodata/repomd.xml" }
    $href = $primary.location.href
    $gz = Get-UrlBytes "$($Repo.Base)/$href"
    if ($primary.checksum.type -eq 'sha256' -and (Get-BytesSha256 $gz) -ne $primary.checksum.'#text'.ToLowerInvariant()) {
        throw "Checksum mismatch for $($Repo.Base)/$href"
    }
    if ($href -notlike '*.gz') { throw "Unsupported metadata compression: $href (only .gz is supported)" }
    return ConvertFrom-GzipBytes $gz
}

# Calls $OnPackage for every <package> element of a primary.xml document
function Read-RpmPrimaryPackages([string]$XmlText, [scriptblock]$OnPackage) {
    $settings = New-Object System.Xml.XmlReaderSettings
    $settings.IgnoreWhitespace = $true
    $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
    $reader = [System.Xml.XmlReader]::Create((New-Object System.IO.StringReader($XmlText)), $settings)
    $doc = New-Object System.Xml.XmlDocument
    try {
        [void]$reader.MoveToContent()
        while (-not $reader.EOF) {
            if ($reader.NodeType -eq [System.Xml.XmlNodeType]::Element -and $reader.LocalName -eq 'package') {
                $node = $doc.ReadNode($reader)   # also moves the reader past this package
                & $OnPackage $node
            } else {
                [void]$reader.Read()
            }
        }
    } finally {
        $reader.Dispose()
    }
}

function ConvertFrom-RpmPackageNode($Node, $Repo) {
    $p = [ordered]@{
        Name = $null; Arch = $null; Epoch = '0'; Ver = $null; Rel = $null
        SumType = 'sha256'; Sum = $null; Href = $null; Size = 0
        Repo = $Repo; Requires = (New-Object 'System.Collections.Generic.List[string]')
        VersionedRequires = (New-StringSet)
        Provides = (New-Object 'System.Collections.Generic.List[string]')
    }
    foreach ($child in $Node.ChildNodes) {
        switch ($child.LocalName) {
            'name'     { $p.Name = $child.InnerText }
            'arch'     { $p.Arch = $child.InnerText; if ($p.Arch -ne 'x86_64' -and $p.Arch -ne 'noarch') { return $null } }
            'version'  { $p.Epoch = $child.GetAttribute('epoch'); $p.Ver = $child.GetAttribute('ver'); $p.Rel = $child.GetAttribute('rel') }
            'checksum' { $p.SumType = $child.GetAttribute('type'); $p.Sum = $child.InnerText.ToLowerInvariant() }
            'location' { $p.Href = $child.GetAttribute('href') }
            'size'     { $p.Size = [long]$child.GetAttribute('package') }
            'format'   {
                foreach ($f in $child.ChildNodes) {
                    switch ($f.LocalName) {
                        'provides' { foreach ($e in $f.ChildNodes) { $p.Provides.Add($e.GetAttribute('name')) } }
                        'requires' {
                            foreach ($e in $f.ChildNodes) {
                                $p.Requires.Add($e.GetAttribute('name'))
                                if ($e.GetAttribute('flags')) { [void]$p.VersionedRequires.Add($e.GetAttribute('name')) }
                            }
                        }
                        'file'     { $p.Provides.Add($f.InnerText) }
                    }
                }
            }
        }
    }
    $p.Provides.Add($p.Name)
    return [pscustomobject]$p
}

function Test-RpmAssumeInstalled([string]$Name) {
    foreach ($pattern in $RPM_ASSUME_INSTALLED) {
        if ($Name -like $pattern) { return $true }
    }
    return $false
}

# ==============================================================================
# MAIN
# ==============================================================================
$START_TIME = Get-Date

try {
    Write-Host ''
    Write-Host '=========================================='
    Write-Host '  BCAS Offline Software Bundle Builder - RHEL'
    Write-Host '=========================================='
    Write-Host "  Java       : $JAVA_VERSION (Eclipse Temurin JDK, Linux x64)"
    Write-Host "  PostgreSQL : $PG_MAJOR (official PGDG packages)"
    Write-Host "  Date       : $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
    Write-Host '=========================================='
    Write-Host ''
    Write-Host '  Execution Plan:'
    Write-Host '  Phase 1 - Check input and prepare build folder'
    Write-Host "  Phase 2 - Download Java $JAVA_VERSION"
    Write-Host "  Phase 3 - Download PostgreSQL $PG_MAJOR and all its Linux dependencies"
    Write-Host "  Phase 4 - Create $ZIP_NAME"
    Write-Host ''
    Write-Host '  If any phase fails, all changes will be rolled back.'
    Write-Host '=========================================='

    # ==========================================================================
    # PHASE 1: CHECK INPUT AND PREPARE BUILD FOLDER
    # ==========================================================================
    Write-Phase 'PHASE 1: Input Check and Build Folder'

    Write-Step 'Checking the target RHEL version'

    if (-not $OSVersion) {
        Write-Host ''
        Write-Host '  Enter the RHEL version of the server (VERSION_ID).'
        Write-Host '  Find it on the server with:  grep VERSION_ID /etc/os-release'
        Write-Host '  Examples: 8.10, 9.4, 9.6, 10.0'
        $OSVersion = (Read-Host '  RHEL version').Trim()
    }
    $OSVersion = $OSVersion.Trim().Trim('"')

    if ($OSVersion -notmatch '^(\d+)\.(\d+)$') {
        throw "Invalid RHEL version '$OSVersion'. Use MAJOR.MINOR, for example 8.10"
    }
    $RHEL_MAJOR = $Matches[1]
    $RHEL_MINOR = [int]$Matches[2]
    if ($SUPPORTED_RHEL_MAJORS -notcontains $RHEL_MAJOR) {
        throw "RHEL $RHEL_MAJOR is not supported. Supported major versions: $($SUPPORTED_RHEL_MAJORS -join ', ')"
    }
    Write-Info "Target server: RHEL-compatible $OSVersion (x86_64)"
    Write-Done 'Target checked.'

    Write-Step 'Preparing build folder'

    if (-not $OutputDir) { $OutputDir = $PSScriptRoot }
    if (-not $OutputDir) { $OutputDir = (Get-Location).Path }
    $OutputDir = (Resolve-Path -LiteralPath $OutputDir).Path

    # Older .NET Framework versions refuse TLS 1.2 unless it is enabled explicitly
    [System.Net.ServicePointManager]::SecurityProtocol = [System.Net.ServicePointManager]::SecurityProtocol -bor [System.Net.SecurityProtocolType]::Tls12
    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem

    $script:BUILD_DIR   = Join-Path $OutputDir "$($BUILD_NAME)_build"
    $script:ZIP_PATH    = Join-Path $OutputDir $ZIP_NAME
    $script:ZIP_PARTIAL = "$($script:ZIP_PATH).partial"
    $script:ZIP_BACKUP  = "$($script:ZIP_PATH).previous"
    $STAGE_DIR = Join-Path $script:BUILD_DIR $BUNDLE_NAME

    if (Test-Path -LiteralPath $script:BUILD_DIR) {
        Write-Info "Removing leftover build folder from an earlier run: $script:BUILD_DIR"
        Remove-Item -LiteralPath $script:BUILD_DIR -Recurse -Force
    }
    Write-Info "Creating build folder: $script:BUILD_DIR"
    $script:BUILD_DIR_CREATED = $true
    [void](New-Item -ItemType Directory -Path $STAGE_DIR -Force)
    [void](New-Item -ItemType Directory -Path (Join-Path $STAGE_DIR 'java') -Force)
    $REPO_DIR = Join-Path $STAGE_DIR 'postgresql\repo'
    [void](New-Item -ItemType Directory -Path $REPO_DIR -Force)

    Write-Done 'Build folder ready.'
    Write-Done 'PHASE 1 COMPLETED - Input checked and build folder ready.'

    # ==========================================================================
    # PHASE 2: DOWNLOAD JAVA
    # ==========================================================================
    Write-Phase "PHASE 2: Downloading Java $JAVA_VERSION"

    Write-Step "Finding the latest Java $JAVA_VERSION release"
    Write-Info "Querying: $ADOPTIUM_API"
    $javaAssets = (Get-UrlText $ADOPTIUM_API) | ConvertFrom-Json
    $javaAsset = @($javaAssets)[0]
    if (-not $javaAsset -or -not $javaAsset.binary.package.link) {
        throw "Could not find a Java $JAVA_VERSION download for Linux x64."
    }
    $JAVA_RELEASE = $javaAsset.release_name
    $JAVA_FILE    = $javaAsset.binary.package.name
    Write-Info "Release : $JAVA_RELEASE"
    Write-Info "File    : $JAVA_FILE ($(Format-Size $javaAsset.binary.package.size))"
    if ($JAVA_RELEASE -notmatch "^jdk-$JAVA_VERSION[.+]") {
        throw "Unexpected Java release '$JAVA_RELEASE' (expected Java $JAVA_VERSION)."
    }

    Write-Step "Downloading Java $JAVA_VERSION"
    Write-Info "URL: $($javaAsset.binary.package.link)"
    Save-Url $javaAsset.binary.package.link (Join-Path $STAGE_DIR "java\$JAVA_FILE") $javaAsset.binary.package.checksum
    Write-Done "Java downloaded and SHA256 checksum verified."
    Write-Done "PHASE 2 COMPLETED - Java $JAVA_RELEASE downloaded."

    # ==========================================================================
    # PHASE 3: DOWNLOAD POSTGRESQL AND DEPENDENCIES
    # ==========================================================================
    Write-Phase "PHASE 3: Downloading PostgreSQL $PG_MAJOR and Dependencies"

    $BUNDLED = New-Object 'System.Collections.Generic.List[string]'   # lines for packages.txt
    $UNRESOLVED = New-Object 'System.Collections.Generic.List[string]'

    # ----------------------------------------------------------------------
    # Step 3.1: Load repository metadata
    # ----------------------------------------------------------------------
    Write-Step 'Loading package repository metadata'

    # Rocky Linux of the same minor version (current releases live in 'pub', older ones in 'vault')
    $ROCKY_BASE = $null
    foreach ($candidate in @("$ROCKY_PUB/$OSVersion", "$ROCKY_VAULT/$OSVersion")) {
        if (Test-Url "$candidate/BaseOS/x86_64/os/repodata/repomd.xml") { $ROCKY_BASE = $candidate; break }
    }
    if (-not $ROCKY_BASE) {
        $ROCKY_BASE = "$ROCKY_PUB/$RHEL_MAJOR"
        Write-Warn "No Rocky Linux $OSVersion repository found. Using the latest Rocky Linux $RHEL_MAJOR packages instead."
        Write-Warn "If the server is older, update it or build the bundle for a version that exists."
    }

    $rpmRepos = @(
        [pscustomobject]@{ Name = 'pgdg';      Base = "$PGDG_YUM_BASE/rhel-$RHEL_MAJOR-x86_64";    DepPriority = 3 },
        [pscustomobject]@{ Name = 'baseos';    Base = "$ROCKY_BASE/BaseOS/x86_64/os";              DepPriority = 1 },
        [pscustomobject]@{ Name = 'appstream'; Base = "$ROCKY_BASE/AppStream/x86_64/os";           DepPriority = 2 }
    )

    $rpmByName   = New-StringDictionary   # name -> list of packages
    $rpmProvides = New-StringDictionary   # capability / file -> list of packages
    $primaryText = @{}                    # repo name -> primary.xml text (reused when writing the local repo)

    foreach ($repo in $rpmRepos) {
        Write-Info "Reading $($repo.Base) ..."
        $xmlText = Get-RpmPrimaryXml $repo
        $primaryText[$repo.Name] = $xmlText
        $count = 0
        Read-RpmPrimaryPackages $xmlText {
            param($node)
            $pkg = ConvertFrom-RpmPackageNode $node $repo
            if (-not $pkg) { return }
            # Modular packages (dnf module streams) are left out - they cannot be used from a plain repo
            if ($pkg.Rel -match 'module[+_]') { return }
            if ($repo.Name -eq 'pgdg') {
                # PGDG builds tagged 'rhelX.Y' need at least RHEL X.Y; untagged 'rhelX' builds run on any X.*
                if ($pkg.Rel -match 'PGDG\.rhel(\d+)(?:\.(\d+))?') {
                    if ($Matches[1] -ne $RHEL_MAJOR) { return }
                    if ($Matches[2] -and [int]$Matches[2] -gt $RHEL_MINOR) { return }
                }
            }
            Add-ToListDict $rpmByName $pkg.Name $pkg
            foreach ($cap in $pkg.Provides) { Add-ToListDict $rpmProvides $cap $pkg }
            $script:rpmCount++
        }
        Write-Info "  $($script:rpmCount) usable packages."
        $script:rpmCount = 0
    }
    Write-Done 'Repository metadata loaded.'

    # ----------------------------------------------------------------------
    # Step 3.2: Resolve dependencies
    # ----------------------------------------------------------------------
    Write-Step "Resolving PostgreSQL $PG_MAJOR dependencies"

    function Get-BestRpm([string]$Name, [string]$OnlyRepo) {
        $best = $null
        foreach ($candidate in (Get-DictValue $rpmByName $Name)) {
            if ($OnlyRepo -and $candidate.Repo.Name -ne $OnlyRepo) { continue }
            if (-not $best -or (Compare-RpmEvr $candidate $best) -gt 0) { $best = $candidate }
        }
        return $best
    }

    $selected = New-StringDictionary
    $queue    = New-Object System.Collections.Queue
    $resolved = New-StringSet

    foreach ($rootName in $PG_ROOT_PACKAGES) {
        $root = Get-BestRpm $rootName 'pgdg'
        if (-not $root) { throw "Package '$rootName' was not found in the PGDG repository for RHEL $OSVersion." }
        $selected[$root.Name] = $root
        $queue.Enqueue($root)
    }

    while ($queue.Count -gt 0) {
        $pkg = $queue.Dequeue()
        foreach ($req in $pkg.Requires) {
            # A requirement with a version (for example 'openssl-libs = 1:1.1.1k-17') may need a
            # newer package than the server has, so it is bundled even when the package is one
            # that every system has - dnf then upgrades it only if the installed one is too old.
            $versioned = $pkg.VersionedRequires.Contains($req)
            $key = $req
            if ($versioned) { $key = "versioned:$req" }
            if ($resolved.Contains($key)) { continue }
            if ($req.StartsWith('rpmlib(') -or $req.StartsWith('(')) { [void]$resolved.Add($key); continue }

            $providers = Get-DictValue $rpmProvides $req
            if (-not $providers) {
                [void]$UNRESOLVED.Add("$req (needed by $($pkg.Name))")
                [void]$resolved.Add($key)
                continue
            }

            $satisfied = $false
            foreach ($prov in $providers) {
                if ($selected.ContainsKey($prov.Name) -or (-not $versioned -and (Test-RpmAssumeInstalled $prov.Name))) { $satisfied = $true; break }
            }
            if (-not $satisfied) {
                # Prefer: package named like the requirement, then packages every system has,
                # then OS repos over PGDG, then the shortest name
                $reqBase = $req -replace '\(x86-64\)$', ''
                $choice = $providers | Sort-Object `
                    @{ Expression = { if ($_.Name -ceq $reqBase) { 0 } else { 1 } } }, `
                    @{ Expression = { if ($RPM_GLIBC_LANGPACKS -contains $_.Name) { 0 } else { 1 } } }, `
                    @{ Expression = { if (Test-RpmAssumeInstalled $_.Name) { 0 } else { 1 } } }, `
                    @{ Expression = { $_.Repo.DepPriority } }, `
                    @{ Expression = { $_.Name.Length } }, `
                    @{ Expression = { $_.Name } } | Select-Object -First 1
                $chosenNames = @($choice.Name)
                if ($RPM_GLIBC_LANGPACKS -contains $choice.Name) { $chosenNames = $RPM_GLIBC_LANGPACKS }
                foreach ($chosenName in $chosenNames) {
                    $best = Get-BestRpm $chosenName $null
                    if ($best -and -not $selected.ContainsKey($best.Name)) {
                        $selected[$best.Name] = $best
                        $queue.Enqueue($best)
                    }
                }
            }
            [void]$resolved.Add($key)
        }
    }
    Write-Info "$($selected.Count) packages needed (packages present on every RHEL system are only bundled when a newer version is required)."
    $PG_VERSION = $selected["postgresql$PG_MAJOR-server"].Ver
    Write-Info "PostgreSQL version: $PG_VERSION ($($selected["postgresql$PG_MAJOR-server"].Rel))"
    Write-Done 'Dependencies resolved.'

    # ----------------------------------------------------------------------
    # Step 3.3: Download packages
    # ----------------------------------------------------------------------
    Write-Step 'Downloading packages'

    $pkgDir = Join-Path $REPO_DIR 'Packages'
    [void](New-Item -ItemType Directory -Path $pkgDir -Force)
    $totalSize = ($selected.Values | Measure-Object -Property Size -Sum).Sum
    Write-Info "Total download size: $(Format-Size $totalSize)"

    $n = 0
    $selectedSums = New-StringDictionary   # checksum -> package
    foreach ($pkg in ($selected.Values | Sort-Object Name)) {
        $n++
        $fileName = Split-Path -Leaf $pkg.Href
        Write-Info ("[{0,3}/{1}] {2}" -f $n, $selected.Count, $fileName)
        $algorithm = switch ($pkg.SumType) { 'sha' { 'SHA1' } 'sha1' { 'SHA1' } 'sha512' { 'SHA512' } default { 'SHA256' } }
        Save-Url "$($pkg.Repo.Base)/$($pkg.Href)" (Join-Path $pkgDir $fileName) $pkg.Sum $algorithm
        $selectedSums[$pkg.Sum] = $pkg
        [void]$BUNDLED.Add("$($pkg.Name)-$($pkg.Ver)-$($pkg.Rel).$($pkg.Arch)  [$($pkg.Repo.Name)]")
    }
    Write-Done 'All packages downloaded and checksums verified.'

    # ----------------------------------------------------------------------
    # Step 3.4: Create local repository metadata
    # ----------------------------------------------------------------------
    Write-Step 'Creating offline repository metadata (repodata)'

    $sb = New-Object System.Text.StringBuilder
    [void]$sb.Append("<?xml version=`"1.0`" encoding=`"UTF-8`"?>`n")
    [void]$sb.Append("<metadata xmlns=`"$RPM_NS_COMMON`" xmlns:rpm=`"$RPM_NS_RPM`" packages=`"$($selected.Count)`">`n")
    foreach ($repo in $rpmRepos) {
        Read-RpmPrimaryPackages $primaryText[$repo.Name] {
            param($node)
            $sumNode = $null
            foreach ($child in $node.ChildNodes) { if ($child.LocalName -eq 'checksum') { $sumNode = $child; break } }
            if (-not $sumNode) { return }
            $pkg = Get-DictValue $selectedSums $sumNode.InnerText.ToLowerInvariant()
            if (-not $pkg -or $pkg.Repo.Name -ne $repo.Name) { return }
            foreach ($child in $node.ChildNodes) {
                if ($child.LocalName -eq 'location') {
                    $child.SetAttribute('href', 'Packages/' + (Split-Path -Leaf $pkg.Href))
                    $child.RemoveAttribute('base', 'http://www.w3.org/XML/1998/namespace')
                }
            }
            $xml = $node.OuterXml.Replace(" xmlns=`"$RPM_NS_COMMON`"", '').Replace(" xmlns:rpm=`"$RPM_NS_RPM`"", '')
            [void]$sb.Append($xml).Append("`n")
            [void]$selectedSums.Remove($sumNode.InnerText.ToLowerInvariant())
        }
    }
    [void]$sb.Append("</metadata>`n")
    if ($selectedSums.Count -gt 0) { throw "Could not write repository metadata for $($selectedSums.Count) package(s)." }

    $repodataDir = Join-Path $REPO_DIR 'repodata'
    [void](New-Item -ItemType Directory -Path $repodataDir -Force)
    $primaryBytes = (New-Object System.Text.UTF8Encoding($false)).GetBytes($sb.ToString())
    $primaryGz    = ConvertTo-GzipBytes $primaryBytes
    $gzSum        = Get-BytesSha256 $primaryGz
    $openSum      = Get-BytesSha256 $primaryBytes
    $primaryFile  = "$gzSum-primary.xml.gz"
    [System.IO.File]::WriteAllBytes((Join-Path $repodataDir $primaryFile), $primaryGz)
    $timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()

    $repomd = @"
<?xml version="1.0" encoding="UTF-8"?>
<repomd xmlns="http://linux.duke.edu/metadata/repo" xmlns:rpm="http://linux.duke.edu/metadata/rpm">
  <revision>$timestamp</revision>
  <data type="primary">
<checksum type="sha256">$gzSum</checksum>
<open-checksum type="sha256">$openSum</open-checksum>
<location href="repodata/$primaryFile"/>
<timestamp>$timestamp</timestamp>
<size>$($primaryGz.Length)</size>
<open-size>$($primaryBytes.Length)</open-size>
  </data>
</repomd>
"@
    Write-UnixTextFile (Join-Path $repodataDir 'repomd.xml') $repomd
    Write-Done 'Offline repository metadata created.'

    if ($UNRESOLVED.Count -gt 0) {
        Write-Warn 'These requirements were not found in the repositories and are expected to be'
        Write-Warn 'provided by the server itself (normally part of the base OS):'
        foreach ($u in ($UNRESOLVED | Sort-Object -Unique)) { Write-Warn "  - $u" }
    }
    Write-Done "PHASE 3 COMPLETED - PostgreSQL $PG_VERSION and $($BUNDLED.Count) packages downloaded."

    # ==========================================================================
    # PHASE 4: CREATE THE ZIP
    # ==========================================================================
    Write-Phase "PHASE 4: Creating $ZIP_NAME"

    Write-Step 'Writing manifest and checksums'

    $manifest = @"
# BCAS offline software bundle - created by bcas_build_offline_bundle_rhel.ps1
BUNDLE_FORMAT=1
TARGET_OS=$TargetOS
TARGET_VERSION=$OSVersion
ARCH=x86_64
JAVA_VERSION=$JAVA_VERSION
JAVA_RELEASE=$JAVA_RELEASE
JAVA_ARCHIVE=java/$JAVA_FILE
PG_MAJOR=$PG_MAJOR
PG_VERSION=$PG_VERSION
PG_REPO_DIR=postgresql/repo
PACKAGE_COUNT=$($BUNDLED.Count)
BUILT_ON=$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')

"@
    Write-UnixTextFile (Join-Path $STAGE_DIR 'manifest.txt') $manifest
    Write-UnixTextFile (Join-Path $STAGE_DIR 'packages.txt') ((($BUNDLED | Sort-Object) -join "`n") + "`n")

    $sums = New-Object System.Text.StringBuilder
    $stageFiles = Get-ChildItem -LiteralPath $STAGE_DIR -Recurse -File | Sort-Object FullName
    foreach ($file in $stageFiles) {
        $relative = $file.FullName.Substring($STAGE_DIR.Length).TrimStart('\', '/').Replace('\', '/')
        [void]$sums.Append("$(Get-FileHashHex $file.FullName)  $relative`n")
    }
    Write-UnixTextFile (Join-Path $STAGE_DIR 'SHA256SUMS') $sums.ToString()
    Write-Done 'manifest.txt, packages.txt and SHA256SUMS written.'

    Write-Step "Creating $ZIP_NAME"

    if (Test-Path -LiteralPath $script:ZIP_PARTIAL) { Remove-Item -LiteralPath $script:ZIP_PARTIAL -Force }
    $zipStream = [System.IO.File]::Open($script:ZIP_PARTIAL, [System.IO.FileMode]::CreateNew)
    $zip = New-Object System.IO.Compression.ZipArchive($zipStream, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($file in (Get-ChildItem -LiteralPath $STAGE_DIR -Recurse -File | Sort-Object FullName)) {
            # Entry names always use '/' so that Linux unzip creates real folders
            $entryName = "$BUNDLE_NAME/" + $file.FullName.Substring($STAGE_DIR.Length).TrimStart('\', '/').Replace('\', '/')
            $level = [System.IO.Compression.CompressionLevel]::Optimal
            if ($file.Extension -in @('.rpm', '.deb', '.gz', '.xz', '.zip')) { $level = [System.IO.Compression.CompressionLevel]::NoCompression }
            [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $file.FullName, $entryName, $level)
        }
    } finally {
        $zip.Dispose()
        $zipStream.Dispose()
    }

    if (Test-Path -LiteralPath $script:ZIP_PATH) {
        Write-Info "Keeping the previous $ZIP_NAME until the new one is complete..."
        if (Test-Path -LiteralPath $script:ZIP_BACKUP) { Remove-Item -LiteralPath $script:ZIP_BACKUP -Force }
        Move-Item -LiteralPath $script:ZIP_PATH -Destination $script:ZIP_BACKUP
        $script:ZIP_BACKED_UP = $true
    }
    Move-Item -LiteralPath $script:ZIP_PARTIAL -Destination $script:ZIP_PATH
    Write-Done "$ZIP_NAME created ($(Format-Size (Get-Item -LiteralPath $script:ZIP_PATH).Length))."

    Write-Step 'Cleaning up build folder'
    Remove-Item -LiteralPath $script:BUILD_DIR -Recurse -Force
    $script:BUILD_DIR_CREATED = $false
    if ($script:ZIP_BACKED_UP) {
        Remove-Item -LiteralPath $script:ZIP_BACKUP -Force -ErrorAction SilentlyContinue
        $script:ZIP_BACKED_UP = $false
    }
    Write-Done 'Build folder removed.'
    Write-Done "PHASE 4 COMPLETED - $ZIP_NAME is ready."

    $script:SUCCESS = $true

    # ==========================================================================
    # BUILD COMPLETE
    # ==========================================================================
    $elapsed = (Get-Date) - $START_TIME

    Write-Host ''
    Write-Host '=========================================='
    Write-Host '  BCAS OFFLINE BUNDLE CREATED SUCCESSFULLY'
    Write-Host '=========================================='
    Write-Host "  ZIP file    : $script:ZIP_PATH"
    Write-Host "  Target OS   : $TargetOS $OSVersion (x86_64)"
    Write-Host "  Java        : $JAVA_RELEASE"
    Write-Host "  PostgreSQL  : $PG_VERSION ($($BUNDLED.Count) packages incl. dependencies)"
    Write-Host ('  Time taken  : {0} min {1} sec' -f [int][math]::Floor($elapsed.TotalMinutes), $elapsed.Seconds)
    Write-Host ''
    Write-Host '  Next steps - copy these files into ONE folder on the server:'
    Write-Host '    bcas_deployables.zip'
    Write-Host "    $ZIP_NAME"
    Write-Host "    $SETUP_SCRIPT"
    Write-Host '  and run:'
    Write-Host "    sudo bash $SETUP_SCRIPT"
    Write-Host '=========================================='
} catch {
    Write-Host ''
    Write-Err $_.Exception.Message
} finally {
    # Runs on errors and on Ctrl+C as well
    if (-not $script:SUCCESS) {
        Invoke-Rollback
        exit 1
    }
}
exit 0
