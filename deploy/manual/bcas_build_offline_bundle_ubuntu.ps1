<#
==============================================================================
 BCAS Offline Software Bundle Builder - Ubuntu  (run on WINDOWS, needs internet)
==============================================================================

 Usage:
   1. Open PowerShell in the folder that contains this script.
   2. Run (you are asked for the server's OS version):
        powershell -ExecutionPolicy Bypass -File .\bcas_build_offline_bundle_ubuntu.ps1
      or pass the version directly:
        powershell -ExecutionPolicy Bypass -File .\bcas_build_offline_bundle_ubuntu.ps1 -OSVersion 24.04

   -OSVersion must be the VERSION_ID of the Ubuntu server. On the server run:
        grep VERSION_ID /etc/os-release
   Supported Ubuntu versions: 22.04, 24.04, 26.04.

 What this script does:
   Phase 1 - Checks the input and prepares a build folder
   Phase 2 - Downloads Java 21 (Eclipse Temurin JDK for Linux x64)
   Phase 3 - Downloads PostgreSQL 16 (official PGDG packages) together with every
             Linux package it depends on (dependencies from the Ubuntu archive), and turns them into a
             local package repository that the server can install from without internet
   Phase 4 - Writes a manifest + SHA256 checksums and creates 'bcas_softwares_ubuntu.zip'

 If any step fails, ALL changes are rolled back automatically (the build folder and
 any half-written ZIP are removed, and an older 'bcas_softwares_ubuntu.zip' is restored).

 Output ZIP structure:
   bcas_softwares_ubuntu.zip
   `-- bcas_softwares/
       |-- manifest.txt            target OS, Java and PostgreSQL versions
       |-- SHA256SUMS              checksum of every file in the bundle
       |-- packages.txt            list of bundled Linux packages
       |-- java/OpenJDK21U-jdk_x64_linux_hotspot_<version>.tar.gz
       `-- postgresql/repo/        offline package repository (*.deb + Packages + Release)

 Copy to ONE folder on the Ubuntu server and run the setup script with sudo:
   bcas_deployables.zip
   bcas_softwares_ubuntu.zip
   bcas_setup_ubuntu_offline.sh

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

$TargetOS     = 'ubuntu'
$BUNDLE_NAME  = 'bcas_softwares'          # folder inside the ZIP
$BUILD_NAME   = 'bcas_softwares_ubuntu'
$ZIP_NAME     = "$BUILD_NAME.zip"
$SETUP_SCRIPT = 'bcas_setup_ubuntu_offline.sh'

$ADOPTIUM_API    = "https://api.adoptium.net/v3/assets/latest/$JAVA_VERSION/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse"
$PGDG_APT_BASE   = 'https://apt.postgresql.org/pub/repos/apt'
$UBUNTU_ARCHIVE  = 'https://archive.ubuntu.com/ubuntu'
$UBUNTU_SECURITY = 'https://security.ubuntu.com/ubuntu'

$UBUNTU_CODENAMES = [ordered]@{ '22.04' = 'jammy'; '24.04' = 'noble'; '26.04' = 'resolute' }

# PostgreSQL packages to install (everything they need is resolved automatically)
$PG_ROOT_PACKAGES = @("postgresql-$PG_MAJOR", "postgresql-client-$PG_MAJOR")   # contrib is part of postgresql-16

# Packages with 'Essential: yes' or 'Priority: required' are present on every Ubuntu
# system and are not bundled, which keeps the ZIP small.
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
# Version comparison (same rules as dpkg --compare-versions)
# ------------------------------------------------------------------------------
function Get-DebCharOrder([string]$S, [int]$Index) {
    if ($Index -ge $S.Length) { return 0 }
    $c = $S[$Index]
    if ([char]::IsDigit($c)) { return 0 }
    if ([char]::IsLetter($c)) { return [int]$c }
    if ($c -eq '~') { return -1 }
    return [int]$c + 256
}

function Compare-DebVersionPart([string]$A, [string]$B) {
    $i = 0; $j = 0
    while ($i -lt $A.Length -or $j -lt $B.Length) {
        $firstDiff = 0
        while (($i -lt $A.Length -and -not [char]::IsDigit($A[$i])) -or ($j -lt $B.Length -and -not [char]::IsDigit($B[$j]))) {
            $ac = Get-DebCharOrder $A $i
            $bc = Get-DebCharOrder $B $j
            if ($ac -ne $bc) { return $ac - $bc }
            $i++; $j++
        }
        while ($i -lt $A.Length -and $A[$i] -eq '0') { $i++ }
        while ($j -lt $B.Length -and $B[$j] -eq '0') { $j++ }
        while ($i -lt $A.Length -and [char]::IsDigit($A[$i]) -and $j -lt $B.Length -and [char]::IsDigit($B[$j])) {
            if ($firstDiff -eq 0) { $firstDiff = [int]$A[$i] - [int]$B[$j] }
            $i++; $j++
        }
        if ($i -lt $A.Length -and [char]::IsDigit($A[$i])) { return 1 }
        if ($j -lt $B.Length -and [char]::IsDigit($B[$j])) { return -1 }
        if ($firstDiff -ne 0) { return $firstDiff }
    }
    return 0
}

function Split-DebVersion([string]$Version) {
    $epoch = 0
    $rest = $Version
    $colon = $Version.IndexOf(':')
    if ($colon -gt 0) { [void][int]::TryParse($Version.Substring(0, $colon), [ref]$epoch); $rest = $Version.Substring($colon + 1) }
    $upstream = $rest; $revision = ''
    $dash = $rest.LastIndexOf('-')
    if ($dash -ge 0) { $upstream = $rest.Substring(0, $dash); $revision = $rest.Substring($dash + 1) }
    return @($epoch, $upstream, $revision)
}

function Compare-DebVersion([string]$A, [string]$B) {
    $va = Split-DebVersion $A
    $vb = Split-DebVersion $B
    if ($va[0] -ne $vb[0]) { if ($va[0] -gt $vb[0]) { return 1 } else { return -1 } }
    $c = Compare-DebVersionPart $va[1] $vb[1]
    if ($c -ne 0) { return $c }
    return Compare-DebVersionPart $va[2] $vb[2]
}

# ==============================================================================
# MAIN
# ==============================================================================
$START_TIME = Get-Date

try {
    Write-Host ''
    Write-Host '=========================================='
    Write-Host '  BCAS Offline Software Bundle Builder - Ubuntu'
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

    Write-Step 'Checking the target Ubuntu version'

    if (-not $OSVersion) {
        Write-Host ''
        Write-Host '  Enter the Ubuntu version of the server (VERSION_ID).'
        Write-Host '  Find it on the server with:  grep VERSION_ID /etc/os-release'
        Write-Host "  Supported: $($UBUNTU_CODENAMES.Keys -join ', ')"
        $OSVersion = (Read-Host '  Ubuntu version').Trim()
    }
    $OSVersion = $OSVersion.Trim().Trim('"')

    if (-not $UBUNTU_CODENAMES.Contains($OSVersion)) {
        throw "Ubuntu $OSVersion is not supported. Supported versions: $($UBUNTU_CODENAMES.Keys -join ', ')"
    }
    $UBUNTU_CODENAME = $UBUNTU_CODENAMES[$OSVersion]
    Write-Info "Target server: Ubuntu $OSVersion ($UBUNTU_CODENAME, amd64)"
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

    # Step 3.1: Load package indexes
    # ----------------------------------------------------------------------
    Write-Step 'Loading package indexes'

    $debIndexes = @(
        [pscustomobject]@{ Base = $UBUNTU_ARCHIVE;  Dist = $UBUNTU_CODENAME;               Component = 'main' },
        [pscustomobject]@{ Base = $UBUNTU_ARCHIVE;  Dist = $UBUNTU_CODENAME;               Component = 'universe' },
        [pscustomobject]@{ Base = $UBUNTU_ARCHIVE;  Dist = "$UBUNTU_CODENAME-updates";     Component = 'main' },
        [pscustomobject]@{ Base = $UBUNTU_ARCHIVE;  Dist = "$UBUNTU_CODENAME-updates";     Component = 'universe' },
        [pscustomobject]@{ Base = $UBUNTU_SECURITY; Dist = "$UBUNTU_CODENAME-security";    Component = 'main' },
        [pscustomobject]@{ Base = $UBUNTU_SECURITY; Dist = "$UBUNTU_CODENAME-security";    Component = 'universe' },
        [pscustomobject]@{ Base = $PGDG_APT_BASE;   Dist = "$UBUNTU_CODENAME-pgdg";        Component = 'main' }
    )

    $debByName   = New-StringDictionary   # package name -> newest package
    $debProvides = New-StringDictionary   # virtual package name -> list of package names

    foreach ($index in $debIndexes) {
        $url = "$($index.Base)/dists/$($index.Dist)/$($index.Component)/binary-amd64/Packages.gz"
        Write-Info "Reading $url ..."
        $text = ConvertFrom-GzipBytes (Get-UrlBytes $url)
        $count = 0
        foreach ($stanza in ($text -split "\n\s*\n")) {
            if ($stanza.Length -lt 10) { continue }
            $p = @{ Package = $null; Version = $null; Architecture = $null; Depends = ''; 'Pre-Depends' = ''; Provides = '';
                    Filename = $null; SHA256 = $null; Size = 0; Priority = ''; Essential = '' }
            foreach ($line in $stanza.Split("`n")) {
                if ($line.Length -eq 0 -or $line[0] -eq ' ') { continue }
                $colon = $line.IndexOf(': ')
                if ($colon -lt 1) { continue }
                $key = $line.Substring(0, $colon)
                if ($p.ContainsKey($key)) { $p[$key] = $line.Substring($colon + 2).Trim() }
            }
            if (-not $p.Package -or -not $p.Filename) { continue }
            if ($p.Architecture -ne 'amd64' -and $p.Architecture -ne 'all') { continue }

            $pkg = [pscustomobject]@{
                Name = $p.Package; Version = $p.Version; Filename = $p.Filename; SHA256 = $p.SHA256
                Size = [long]$p.Size; Base = $index.Base; Stanza = $stanza.Trim()
                Depends = (@($p.'Pre-Depends', $p.Depends) | Where-Object { $_ }) -join ', '
                Provides = $p.Provides
                Required = ($p.Priority -eq 'required' -or $p.Essential -eq 'yes')
            }
            $existing = Get-DictValue $debByName $pkg.Name
            if (-not $existing -or (Compare-DebVersion $pkg.Version $existing.Version) -gt 0) {
                if ($existing) { $pkg.Required = $pkg.Required -or $existing.Required }
                $debByName[$pkg.Name] = $pkg
            }
            if ($pkg.Provides) {
                foreach ($virt in $pkg.Provides.Split(',')) {
                    $vname = ($virt.Trim() -split '[\s(]')[0]
                    if ($vname) { Add-ToListDict $debProvides $vname $pkg.Name }
                }
            }
            $count++
        }
        Write-Info "  $count packages."
    }
    Write-Done 'Package indexes loaded.'

    # ----------------------------------------------------------------------
    # Step 3.2: Resolve dependencies
    # ----------------------------------------------------------------------
    Write-Step "Resolving PostgreSQL $PG_MAJOR dependencies"

    $selected = New-StringDictionary
    $queue    = New-Object System.Collections.Queue
    $resolved = New-StringSet

    # A name is satisfied when it is selected already, or always installed on Ubuntu
    # With -Versioned (a dependency like 'perl-base (= 5.38.2-3.2ubuntu0.6)') the server's copy may
    # be too old, so the package is bundled anyway - apt then upgrades it only if it has to.
    function Test-DebSatisfied([string]$Name, [bool]$Versioned) {
        $real = Get-DictValue $debByName $Name
        if ($real -and ($selected.ContainsKey($Name) -or ($real.Required -and -not $Versioned))) { return $true }
        foreach ($provider in (Get-DictValue $debProvides $Name)) {
            $pp = Get-DictValue $debByName $provider
            if ($selected.ContainsKey($provider) -or ($pp -and $pp.Required -and -not $Versioned)) { return $true }
        }
        return $false
    }

    foreach ($rootName in $PG_ROOT_PACKAGES) {
        $root = Get-DictValue $debByName $rootName
        if (-not $root) { throw "Package '$rootName' was not found for Ubuntu $OSVersion." }
        $selected[$root.Name] = $root
        $queue.Enqueue($root)
    }

    while ($queue.Count -gt 0) {
        $pkg = $queue.Dequeue()
        if (-not $pkg.Depends) { continue }
        foreach ($group in $pkg.Depends.Split(',')) {
            $group = $group.Trim()
            if (-not $group -or $resolved.Contains($group)) { continue }
            $alternatives = @()
            $versioned = $group.Contains('(')
            foreach ($alt in $group.Split('|')) {
                $name = (($alt.Trim() -split '[\s(]')[0] -split ':')[0]
                if ($name) { $alternatives += $name }
            }
            $done = $false
            foreach ($name in $alternatives) { if (Test-DebSatisfied $name $versioned) { $done = $true; break } }
            if (-not $done) {
                foreach ($name in $alternatives) {
                    $choice = Get-DictValue $debByName $name
                    if (-not $choice) {
                        $providers = Get-DictValue $debProvides $name
                        if ($providers) { $choice = Get-DictValue $debByName (@($providers | Sort-Object)[0]) }
                    }
                    if ($choice) {
                        $selected[$choice.Name] = $choice
                        $queue.Enqueue($choice)
                        $done = $true
                        break
                    }
                }
            }
            if (-not $done) { [void]$UNRESOLVED.Add("$group (needed by $($pkg.Name))") }
            [void]$resolved.Add($group)
        }
    }
    Write-Info "$($selected.Count) packages needed (packages present on every Ubuntu system are only bundled when a newer version is required)."
    $PG_VERSION = ($selected["postgresql-$PG_MAJOR"].Version -split '-')[0]
    Write-Info "PostgreSQL version: $($selected["postgresql-$PG_MAJOR"].Version)"
    Write-Done 'Dependencies resolved.'

    # ----------------------------------------------------------------------
    # Step 3.3: Download packages
    # ----------------------------------------------------------------------
    Write-Step 'Downloading packages'

    $totalSize = ($selected.Values | Measure-Object -Property Size -Sum).Sum
    Write-Info "Total download size: $(Format-Size $totalSize)"

    $n = 0
    $packagesIndex = New-Object System.Text.StringBuilder
    foreach ($pkg in ($selected.Values | Sort-Object Name)) {
        $n++
        $fileName = Split-Path -Leaf $pkg.Filename
        Write-Info ("[{0,3}/{1}] {2}" -f $n, $selected.Count, $fileName)
        Save-Url "$($pkg.Base)/$($pkg.Filename)" (Join-Path $REPO_DIR $fileName) $pkg.SHA256
        $stanza = [regex]::Replace($pkg.Stanza, '(?m)^Filename: .*$', "Filename: ./$fileName")
        [void]$packagesIndex.Append($stanza).Append("`n`n")
        [void]$BUNDLED.Add("$($pkg.Name)_$($pkg.Version)")
    }
    Write-Done 'All packages downloaded and checksums verified.'

    # ----------------------------------------------------------------------
    # Step 3.4: Create local repository index
    # ----------------------------------------------------------------------
    Write-Step 'Creating offline repository index (Packages + Release)'

    $packagesPath = Join-Path $REPO_DIR 'Packages'
    Write-UnixTextFile $packagesPath $packagesIndex.ToString()
    $packagesSum  = Get-FileHashHex $packagesPath
    $packagesSize = (Get-Item -LiteralPath $packagesPath).Length
    $releaseDate  = [DateTime]::UtcNow.ToString('ddd, dd MMM yyyy HH:mm:ss', [Globalization.CultureInfo]::InvariantCulture) + ' UTC'
    $release = @"
Origin: BCAS Offline
Label: BCAS Offline
Suite: bcas-offline
Codename: bcas-offline
Date: $releaseDate
Architectures: amd64 all
Components: main
Description: BCAS offline PostgreSQL $PG_MAJOR packages for Ubuntu $OSVersion
SHA256:
 $packagesSum $packagesSize Packages

"@
    Write-UnixTextFile (Join-Path $REPO_DIR 'Release') $release
    Write-Done 'Offline repository index created.'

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
# BCAS offline software bundle - created by bcas_build_offline_bundle_ubuntu.ps1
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
