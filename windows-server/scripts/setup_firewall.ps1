<#
.SYNOPSIS
    Configures Windows Defender Firewall rules for the ApexPad PC Server.

.DESCRIPTION
    Creates inbound and outbound firewall allow rules for ApexPad's UDP port
    (gameplay, trackpad, heartbeat, LAN discovery) and optional ADB/TCP port so
    Windows Firewall does not silently drop packets from connected Android phones.

    Must be run from an elevated (Administrator) PowerShell prompt.

.PARAMETER Port
    Primary ApexPad UDP and ADB-TCP port (default: 27015).

.PARAMETER IncludeDsu
    Also open the Cemuhook DSU UDP port (default: 26760) if running with --dsu-public.

.PARAMETER DsuPort
    DSU UDP port number (default: 26760).

.PARAMETER Remove
    Removes all ApexPad firewall rules instead of adding them.

.EXAMPLE
    .\setup_firewall.ps1
    .\setup_firewall.ps1 -Port 27015 -IncludeDsu
    .\setup_firewall.ps1 -Remove
#>
[CmdletBinding()]
param(
    [ValidateRange(1024, 65535)]
    [int]$Port = 27015,

    [switch]$IncludeDsu,

    [ValidateRange(1024, 65535)]
    [int]$DsuPort = 26760,

    [switch]$Remove
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Check Administrator elevation
$identity  = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Host "[ApexPad] Administrator privileges are required to modify Windows Firewall rules." -ForegroundColor Yellow
    Write-Host "          Re-run this script from an elevated PowerShell window:" -ForegroundColor Yellow
    Write-Host "          Start-Process pwsh -Verb RunAs -ArgumentList '-File `"$PSCommandPath`" -Port $Port'" -ForegroundColor Cyan
    exit 1
}

$rulePrefix = "ApexPad Server"

# Clean up any previously created ApexPad rules for idempotency
$existing = Get-NetFirewallRule -DisplayName "$rulePrefix*" -ErrorAction SilentlyContinue
if ($existing) {
    Write-Host "[ApexPad] Removing existing firewall rules..." -ForegroundColor DarkGray
    $existing | Remove-NetFirewallRule
}

if ($Remove) {
    Write-Host "[ApexPad] All ApexPad firewall rules have been removed." -ForegroundColor Green
    exit 0
}

Write-Host "[ApexPad] Adding Windows Firewall rules (Private, Domain, and LocalSubnet Public for USB Tethering)..." -ForegroundColor Cyan

# 1. Primary UDP (Inbound + Outbound) — Wi-Fi LAN, Hotspot, USB RNDIS, Discovery
#    Scoped to LocalSubnet on Public so Windows' default Public profile for Android USB Tethering
#    works immediately without exposing the port to external internet traffic.
New-NetFirewallRule `
    -DisplayName "$rulePrefix (UDP $Port In)" `
    -Direction Inbound `
    -Protocol UDP `
    -LocalPort $Port `
    -RemoteAddress LocalSubnet `
    -Action Allow `
    -Profile Any `
    -Description "Allows inbound ApexPad controller, trackpad, heartbeat, and LAN discovery UDP packets on local LAN/USB subnets." | Out-Null

New-NetFirewallRule `
    -DisplayName "$rulePrefix (UDP $Port Out)" `
    -Direction Outbound `
    -Protocol UDP `
    -LocalPort $Port `
    -RemoteAddress LocalSubnet `
    -Action Allow `
    -Profile Any `
    -Description "Allows outbound ApexPad rumble feedback and heartbeat reply UDP packets on local LAN/USB subnets." | Out-Null

# 2. Optional ADB Reverse / Direct TCP (Inbound + Outbound)
New-NetFirewallRule `
    -DisplayName "$rulePrefix (TCP $Port In)" `
    -Direction Inbound `
    -Protocol TCP `
    -LocalPort $Port `
    -RemoteAddress LocalSubnet `
    -Action Allow `
    -Profile Any `
    -Description "Allows inbound ApexPad ADB reverse / direct TCP_NODELAY connections on local subnets." | Out-Null

New-NetFirewallRule `
    -DisplayName "$rulePrefix (TCP $Port Out)" `
    -Direction Outbound `
    -Protocol TCP `
    -LocalPort $Port `
    -RemoteAddress LocalSubnet `
    -Action Allow `
    -Profile Any `
    -Description "Allows outbound ApexPad TCP feedback responses on local subnets." | Out-Null

# 3. Optional Cemuhook DSU Motion UDP Port
if ($IncludeDsu) {
    New-NetFirewallRule `
        -DisplayName "$rulePrefix (DSU UDP $DsuPort In)" `
        -Direction Inbound `
        -Protocol UDP `
        -LocalPort $DsuPort `
        -RemoteAddress LocalSubnet `
        -Action Allow `
        -Profile Any `
        -Description "Allows inbound Cemuhook DSU 6-axis motion client requests on local subnets." | Out-Null

    New-NetFirewallRule `
        -DisplayName "$rulePrefix (DSU UDP $DsuPort Out)" `
        -Direction Outbound `
        -Protocol UDP `
        -LocalPort $DsuPort `
        -RemoteAddress LocalSubnet `
        -Action Allow `
        -Profile Any `
        -Description "Allows outbound Cemuhook DSU 6-axis motion packets on local subnets." | Out-Null
}

Write-Host ""
Write-Host "[SUCCESS] ApexPad Windows Firewall rules configured (LocalSubnet on Private, Domain & Public):" -ForegroundColor Green
Write-Host "  - UDP Port $Port : Inbound & Outbound ALLOWED (LocalSubnet / USB Tethering / Wi-Fi)"
Write-Host "  - TCP Port $Port : Inbound & Outbound ALLOWED (LocalSubnet / ADB)"
if ($IncludeDsu) {
    Write-Host "  - DSU UDP $DsuPort : Inbound & Outbound ALLOWED (LocalSubnet)"
}
