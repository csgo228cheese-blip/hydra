<#
.SYNOPSIS
    A small client for the HYDRA core's API, so a script (or an assistant) does not have to
    hand-write curl for every call.

.DESCRIPTION
    The core serves its interface and its API on one port. A key is made once in the panel, under
    Account > API Credentials, and is sent as a bearer token. This file is a plain script: dot-source
    it, or run it from a shell that has HYDRA_URL and HYDRA_KEY set.

.EXAMPLE
    $env:HYDRA_URL = 'http://127.0.0.1:8080'
    $env:HYDRA_KEY = 'ptlc_...'
    . .\tools\hydra-api.ps1
    Get-HydraServer | Format-Table identifier, status, name

.EXAMPLE
    Send-HydraCommand -Server survival -Command 'say hello'
#>

[CmdletBinding()]
param(
    [string] $Url = $env:HYDRA_URL,
    [string] $Key = $env:HYDRA_KEY
)

if (-not $Url) { $Url = 'http://127.0.0.1:8080' }
$script:HydraUrl = $Url.TrimEnd('/')
$script:HydraKey = $Key

function Set-HydraKey {
    param([Parameter(Mandatory)][string] $ApiKey, [string] $BaseUrl)
    if ($BaseUrl) { $script:HydraUrl = $BaseUrl.TrimEnd('/') }
    $script:HydraKey = $ApiKey
}

function Invoke-Hydra {
    <#
    .SYNOPSIS
        One API call. Throws with the server's own message instead of a bare status code.
    #>
    param(
        [Parameter(Mandatory)][string] $Path,
        [ValidateSet('GET', 'POST', 'PUT', 'DELETE', 'HEAD')][string] $Method = 'GET',
        $Body,
        [string] $ContentType = 'application/json'
    )

    $headers = @{ Authorization = "Bearer $script:HydraKey" }
    $arguments = @{
        Uri         = "$script:HydraUrl$Path"
        Method      = $Method
        Headers     = $headers
        ErrorAction = 'Stop'
    }
    if ($null -ne $Body) {
        $arguments.Body = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Depth 10 -Compress }
        $arguments.ContentType = $ContentType
    }

    try {
        $response = Invoke-WebRequest @arguments
        if ($response.StatusCode -eq 204 -or [string]::IsNullOrWhiteSpace($response.Content)) { return $null }
        return $response.Content | ConvertFrom-Json
    } catch {
        $detail = $_.Exception.Message
        $payload = $_.ErrorDetails.Message
        if ($payload) {
            try { $detail = ($payload | ConvertFrom-Json).errors[0].detail } catch { }
        }
        throw "HYDRA $Method $Path failed: $detail"
    }
}

function Get-HydraServer {
    param([string] $Server)
    $answer = Invoke-Hydra -Path '/api/client'
    $servers = $answer.data | ForEach-Object {
        [pscustomobject]@{
            identifier  = $_.attributes.identifier
            name        = $_.attributes.name
            status      = $_.attributes.status
            description = $_.attributes.description
            memoryMb    = $_.attributes.limits.memory
            cpuPercent  = $_.attributes.limits.cpu
        }
    }
    if ($Server) { return $servers | Where-Object identifier -eq $Server }
    return $servers
}

function Get-HydraResources {
    param([Parameter(Mandatory)][string] $Server)
    (Invoke-Hydra -Path "/api/client/servers/$Server/resources").attributes
}

function Set-HydraPower {
    param(
        [Parameter(Mandatory)][string] $Server,
        [Parameter(Mandatory)][ValidateSet('start', 'stop', 'restart', 'kill')][string] $Signal
    )
    Invoke-Hydra -Method POST -Path "/api/client/servers/$Server/power" -Body @{ signal = $Signal }
}

function Get-HydraLog {
    param([Parameter(Mandatory)][string] $Server, [int] $Lines = 100)
    (Invoke-Hydra -Path "/api/client/servers/$Server/logs?size=$Lines").data
}

function Send-HydraCommand {
    param([Parameter(Mandatory)][string] $Server, [Parameter(Mandatory)][string] $Command)
    Invoke-Hydra -Method POST -Path "/api/client/servers/$Server/command" -Body @{ command = $Command }
}

function Get-HydraFile {
    param([Parameter(Mandatory)][string] $Server, [Parameter(Mandatory)][string] $File)
    $response = Invoke-WebRequest -Uri "$script:HydraUrl/api/client/servers/$Server/files/contents?file=$([uri]::EscapeDataString($File))" `
        -Headers @{ Authorization = "Bearer $script:HydraKey" }
    $response.Content
}

function Set-HydraFile {
    param([Parameter(Mandatory)][string] $Server, [Parameter(Mandatory)][string] $File,
          [Parameter(Mandatory)][string] $Content)
    Invoke-Hydra -Method POST -Path "/api/client/servers/$Server/files/write?file=$([uri]::EscapeDataString($File))" `
        -Body $Content -ContentType 'text/plain'
}

function Get-HydraBackup {
    param([Parameter(Mandatory)][string] $Server)
    $answer = Invoke-Hydra -Path "/api/client/servers/$Server/backups"
    $answer.data | ForEach-Object {
        [pscustomobject]@{
            uuid       = $_.attributes.uuid
            name       = $_.attributes.name
            bytes      = $_.attributes.bytes
            created_at = $_.attributes.created_at
            completed  = $_.attributes.completed
        }
    }
}

function New-HydraBackup {
    param([Parameter(Mandatory)][string] $Server, [string] $Name = '')
    Invoke-Hydra -Method POST -Path "/api/client/servers/$Server/backups" -Body @{ name = $Name }
}

function Get-HydraPlayer {
    param([Parameter(Mandatory)][string] $Server)
    (Invoke-Hydra -Path "/api/client/servers/$Server/players").data
}

function Get-HydraActivity {
    param([Parameter(Mandatory)][string] $Server, [int] $Limit = 25)
    (Invoke-Hydra -Path "/api/client/servers/$Server/activity").data |
        Select-Object -First $Limit |
        ForEach-Object { "{0}  {1}  {2}" -f $_.attributes.timestamp, $_.attributes.event, $_.attributes.description }
}