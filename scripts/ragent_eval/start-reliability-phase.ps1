param(
    [Parameter(Mandatory=$true)]
    [ValidateSet('evidence', 'original', 'grounded', 'tools')]
    [string]$Phase,
    [Parameter(Mandatory=$true)]
    [int]$PreviousProcessId
)

$ErrorActionPreference = 'Stop'
$taskRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$taskOutput = Join-Path $taskRoot 'artifacts/ragent-reliability-20261009'
$taskJar = (Resolve-Path (Join-Path $taskOutput 'candidate-bootstrap.jar')).Path
$taskJava = 'C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot\bin\java.exe'
$previous = if ($PreviousProcessId -gt 0) { Get-CimInstance Win32_Process -Filter "ProcessId = $PreviousProcessId" } else { $null }
if ($PreviousProcessId -gt 0 -and (!$previous -or $previous.ExecutablePath -ne $taskJava)) {
    throw 'Previous backend identity could not be verified.'
}
$allowedJars = @((Join-Path $taskRoot 'bootstrap/target/bootstrap-0.0.1-SNAPSHOT.jar'), $taskJar)
$matched = $false
foreach ($allowed in $allowedJars) {
    if ($previous -and ($previous.CommandLine.Contains($allowed) -or $previous.CommandLine.Contains($allowed.Replace('\','/')))) {
        $matched = $true
    }
}
if ($PreviousProcessId -gt 0 -and !$matched) { throw 'Refuse to stop a process outside the verified experiment backend paths.' }
$listeners = @(Get-NetTCPConnection -LocalPort 9090 -State Listen -ErrorAction SilentlyContinue)
if (($PreviousProcessId -gt 0 -and !$listeners) -or @($listeners | Where-Object { $_.OwningProcess -ne $PreviousProcessId }).Count) {
    throw 'Port 9090 ownership does not match the previous backend.'
}

$flags = switch ($Phase) {
    'evidence' { @('true','false','false','false') }
    'original' { @('true','true','false','false') }
    'grounded' { @('true','true','true','false') }
    'tools' { @('true','true','true','true') }
}
$flagNames = @('evidence-identity','original-question','grounded-answer','tool-guidance')
$arguments = @("-Djdk.net.unixdomain.tmpdir=$($taskRoot.Replace('\','/'))/.tmp-uds", '-jar', $taskJar, '--server.address=127.0.0.1')
for ($i = 0; $i -lt 4; $i++) { $arguments += "--rag.reliability.$($flagNames[$i])=$($flags[$i])" }
$stdout = Join-Path $taskOutput "backend-$Phase.stdout.log"
$stderr = Join-Path $taskOutput "backend-$Phase.stderr.log"
if ((Test-Path -LiteralPath $stdout) -or (Test-Path -LiteralPath $stderr)) {
    throw 'Phase startup logs already exist; refuse to overwrite an earlier execution.'
}
if ($PreviousProcessId -gt 0) {
    Stop-Process -Id $PreviousProcessId
    $previousProcess = Get-Process -Id $PreviousProcessId -ErrorAction SilentlyContinue
    if ($previousProcess) { $previousProcess.WaitForExit(15000) | Out-Null }
}
if (Get-NetTCPConnection -LocalPort 9090 -State Listen -ErrorAction SilentlyContinue) {
    throw 'Previous backend still owns the port; no candidate launched.'
}
$launched = Start-Process -FilePath $taskJava -ArgumentList $arguments -WorkingDirectory $taskRoot -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
$launchRecord = [ordered]@{
    phase = $Phase
    pid = $launched.Id
    jar = $taskJar
    jar_sha256 = (Get-FileHash -LiteralPath $taskJar -Algorithm SHA256).Hash.ToLowerInvariant()
    launch_arguments = $arguments
    previous_process_id = $PreviousProcessId
    recorded_at = (Get-Date).ToUniversalTime().ToString('o')
    readiness = 'process_started_only'
}
# Generated run metadata, not source code; credentials are never included.
$launchRecord | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $taskOutput "launch-$Phase.json") -Encoding utf8
$launchRecord | ConvertTo-Json -Depth 5
