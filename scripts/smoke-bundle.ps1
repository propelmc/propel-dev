# Runs a Windows release archive (cli/build/dist/propel-dev-*.zip) the way a user without Java
# would: no JAVA_HOME, and a PATH of Windows' own directories, which hold no `java`. It has to print
# its version, its help and answer `--doctor --json` from its bundled runtime, from a directory with
# a space in its name, as a user's home may have, and start a session in the background, which gets no
# further than a Propel that isn't there. smoke-bundle.sh does the same, and more, for the .tar.gz of
# Linux and macOS.
#
#   scripts/smoke-bundle.ps1 ARCHIVE [VERSION]
param(
  [Parameter(Mandatory = $true)][string]$Archive,
  [string]$Version = ''
)
$ErrorActionPreference = 'Stop'

$work = Join-Path ([IO.Path]::GetTempPath()) ("propel dev smoke " + [guid]::NewGuid())
New-Item -ItemType Directory -Path $work | Out-Null
try {
  Expand-Archive -Path $Archive -DestinationPath $work
  $launcher = Join-Path $work 'bin\propel-dev.cmd'

  Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
  $env:PATH = "$env:SystemRoot\System32;$env:SystemRoot"
  if (Get-Command java -ErrorAction SilentlyContinue) { throw 'smoke: java is on the stripped PATH' }

  $out = (& $launcher --version | Out-String).Trim()
  Write-Output $out
  if ($LASTEXITCODE -ne 0 -or -not $out.StartsWith("propel-dev $Version")) {
    throw "smoke: --version said '$out' (exit $LASTEXITCODE)"
  }

  $help = (& $launcher --help | Out-String)
  if ($LASTEXITCODE -ne 0 -or -not $help.Contains('Usage: propel dev')) {
    throw "smoke: --help said '$help' (exit $LASTEXITCODE)"
  }

  Push-Location $work
  try { $doctor = (& $launcher --doctor --json | Out-String) } finally { Pop-Location }
  Write-Output $doctor
  if ($LASTEXITCODE -ne 0) { throw "smoke: --doctor --json ended with $LASTEXITCODE" }
  $checks = ($doctor | ConvertFrom-Json).checks
  $java = $checks | Where-Object id -eq 'dev.java'
  if ($java.status -ne 'pass' -or -not $java.summary.StartsWith('bundled Java ')) {
    throw "smoke: --doctor --json did not find the bundled runtime: $($java.summary)"
  }
  $jars = $checks | Where-Object id -eq 'dev.jars'
  if ($jars.status -ne 'pass') { throw "smoke: the embedded jars are broken: $($jars.summary)" }

  Push-Location $work
  try {
    $null | & $launcher new smoke --author Smoke
    Set-Location smoke
    $env:PROPEL_HOME = Join-Path $work 'propel-home'
    $env:PROPEL_HOST = 'http://127.0.0.1:9'
    $env:PROPEL_API_TOKEN = 'smoke'
    $said = (& $launcher --detach --eula --json 2>&1 | ForEach-Object { "$_" }) -join "`n"
  } finally { Pop-Location }
  Write-Output $said
  if ($LASTEXITCODE -ne 13 -or -not $said.Contains('"daemon_unreachable"')) {
    throw "smoke: --detach ended with $LASTEXITCODE"
  }
  if (-not (Test-Path (Join-Path $work 'propel-home\dev-cache'))) { throw 'smoke: the session kept its cache elsewhere' }

  Write-Output "smoke: $Archive runs without Java"
} finally {
  Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
}
# Without this it would end with the last exit code from above, which is the 13 of --detach.
exit 0
