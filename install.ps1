param(
    [string]$PiSource = 'C:\external\pi',
    [string]$SearxngSource = 'C:\external\searxng'
)

$ErrorActionPreference = 'Stop'

foreach ($command in @('python', 'node', 'pnpm', 'git')) {
    if (-not (Get-Command $command -ErrorAction SilentlyContinue)) {
        throw "Install $command and add it to PATH before running this script."
    }
}

& python (Join-Path $PSScriptRoot 'scripts\install\acquire_environment.py') --pi-source $PiSource --searxng-source $SearxngSource
if ($LASTEXITCODE -ne 0) {
    throw 'Dependency installation failed.'
}

Write-Output 'Dependencies are ready.'
