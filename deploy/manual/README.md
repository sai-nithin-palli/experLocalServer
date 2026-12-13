# BCAS manual (offline) deployment

Use these scripts when the Linux server has **no internet access**. They do the same
deployment as `deploy/bcas_setup.sh` (Ubuntu) and `deploy/bcas_setup_rhel.sh` (RHEL),
with the same versions (Java 21, PostgreSQL 16), folders (`/opt/BCAS/...`), database
setup and automatic rollback. The only difference is that Java and PostgreSQL come from a
ZIP built on Windows instead of the internet.

| Script | Runs on | Creates / does |
|---|---|---|
| `bcas_build_offline_bundle_rhel.ps1` | Windows PC with internet | `bcas_softwares_rhel.zip` - Java 21 + PostgreSQL 16 RPMs and every RPM they need |
| `bcas_build_offline_bundle_ubuntu.ps1` | Windows PC with internet | `bcas_softwares_ubuntu.zip` - Java 21 + PostgreSQL 16 .debs and every .deb they need |
| `bcas_setup_rhel_offline.sh` | RHEL / Rocky / AlmaLinux / Oracle Linux 8, 9, 10 (x86_64) | Offline version of `bcas_setup_rhel.sh` |
| `bcas_setup_ubuntu_offline.sh` | Ubuntu 22.04, 24.04, 26.04 (amd64) | Offline version of `bcas_setup.sh` |

## Step 1 - on the server: find the OS version

```bash
grep VERSION_ID /etc/os-release
```

The ZIP is built for that exact version (for example `8.10` or `24.04`), because the
PostgreSQL packages and their dependencies differ between OS releases.

## Step 2 - on Windows: build the ZIP

RHEL server (for example 8.10):

```powershell
powershell -ExecutionPolicy Bypass -File .\bcas_build_offline_bundle_rhel.ps1 -OSVersion 8.10
```

Ubuntu server (for example 24.04):

```powershell
powershell -ExecutionPolicy Bypass -File .\bcas_build_offline_bundle_ubuntu.ps1 -OSVersion 24.04
```

Without `-OSVersion` the script asks for it. Both scripts are written for the Windows
PowerShell 5.1 that comes with Windows 10/11 (no install needed) and also run in PowerShell 7.
A build takes a few minutes; the ZIP is about 250-300 MB. What gets downloaded:

- Java 21: latest Eclipse Temurin JDK 21 for Linux x64 (from api.adoptium.net), SHA256-checked
- PostgreSQL 16: official PGDG packages (download.postgresql.org / apt.postgresql.org) plus
  every dependency the server could be missing (from Rocky Linux of the same version for RHEL,
  from the Ubuntu archive for Ubuntu), each SHA256-checked, arranged as a local package repository

If anything fails, the build folder and partial ZIP are removed and an older ZIP is restored.

## Step 3 - on the server: deploy

Copy these files into **one folder** on the server:

| RHEL | Ubuntu |
|---|---|
| `bcas_deployables.zip` | `bcas_deployables.zip` |
| `bcas_softwares_rhel.zip` | `bcas_softwares_ubuntu.zip` |
| `bcas_setup_rhel_offline.sh` | `bcas_setup_ubuntu_offline.sh` |

Then run:

```bash
sudo bash bcas_setup_rhel_offline.sh
```

or on Ubuntu:

```bash
sudo bash bcas_setup_ubuntu_offline.sh
```

The script checks that the ZIP was built for this OS version and verifies every file's
checksum before it changes anything. If any step fails (or you press Ctrl+C), it rolls
everything back: database, `pg_hba.conf`, the PostgreSQL packages it installed (exactly those,
nothing else), the `java` / `keytool` alternatives (an older Java that was the default before
becomes the default again), `.bashrc` (restored byte-for-byte), and `/opt/BCAS`.

One thing a rollback cannot undo: if the server has an *outdated* system library that
PostgreSQL needs in a newer version (for example `openssl-libs` on an un-patched RHEL 8), the
install upgrades it from the bundle. The older version is not available offline, so that
library stays upgraded. The script prints a `[WARNING]` naming such packages, both during the
install and during a rollback. On an up-to-date server nothing is upgraded.

## Servers that already have Java or PostgreSQL pieces

- An existing Java (for example OpenJDK 1.8) stays installed. Java 21 becomes the system
  `java` and `keytool` (as installing the `java-21-openjdk` package would do), and `JAVA_HOME`
  in `.bashrc` points to Java 21. Anything that needs Java 1.8 can still run it by full path
  (`/usr/lib/jvm/java-1.8.0-openjdk-*/jre/bin/java`).
- RHEL's own `libpq` (pulled in by `pcp-pmda-postgresql`, for example) is not touched;
  PostgreSQL 16 from PGDG installs next to it in `/usr/pgsql-16`.

## What ends up on the server

```
/opt/BCAS/
|-- BCASSoftwaresDownloads/
|   |-- jdk-21.x.x+x/              Java 21 (unpacked)
|   |-- java -> jdk-21.x.x+x       JAVA_HOME
|   |-- postgresql -> /usr/pgsql-16 (RHEL) or /usr/lib/postgresql/16 (Ubuntu)
|   |-- postgresql-repo/           offline packages used for the install
|   |-- OpenJDK21U-jdk_x64_linux_hotspot_*.tar.gz
|   |-- bcas_softwares_manifest.txt
|   |-- bcas_installed_packages.txt
|-- BCASDeploy/                    bcas.jar, application.properties, Deploy.sh
|-- DBScripts/                     the three SQL scripts
```

Differences from the online scripts, for reference:

- RHEL: PostgreSQL 16 comes from PGDG, so the service is `postgresql-16`, the data folder is
  `/var/lib/pgsql/16/data` and the binaries are in `/usr/pgsql-16/bin` (the online script uses
  the RHEL `postgresql:16` module: service `postgresql`, data in `/var/lib/pgsql/data`).
- Ubuntu: PostgreSQL 16 from PGDG, same service name (`postgresql`) and paths as the online script.
- Java is the Temurin JDK 21 in `/opt/BCAS/BCASSoftwaresDownloads`, registered as the system
  `java`/`javac`/`keytool` through `alternatives`, so it works system-wide just as the OS package.
- The scripts do not open firewall ports (neither do the online ones). PostgreSQL only listens
  on localhost; if the BCAS application port must be reachable from other machines, open it
  with `firewall-cmd` (RHEL) or `ufw` (Ubuntu).
