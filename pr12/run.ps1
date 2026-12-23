#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $SourceRoot,
    [Parameter(Mandatory)] [string] $JdkHome,
    [Parameter(Mandatory)] [string] $HbkDir,
    [Parameter(Mandatory)] [string] $DependenciesDir,
    [Parameter(Mandatory)] [string] $WorkDir,
    [switch] $VerifyOnly
)

$ErrorActionPreference = 'Stop'
$clock = [Diagnostics.Stopwatch]::StartNew()
$budgetMs = 480000
$utf8 = [Text.UTF8Encoding]::new($false)
$ordinal = [StringComparison]::Ordinal
$pathComparison = [StringComparison]::OrdinalIgnoreCase
if (!$IsWindows) { throw 'This harness requires Windows' }

function Full-Path([string] $path) {
    $resolved = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($path)
    if ($resolved -match '[;*]') { throw 'Paths must not contain a classpath separator or wildcard' }
    return [IO.Path]::TrimEndingDirectorySeparator($resolved)
}

function Assert-PlainDirectory([string] $path) {
    if (![IO.Directory]::Exists($path)) { throw "Missing directory: $path" }
    for ($dir = [IO.DirectoryInfo]::new($path); $null -ne $dir; $dir = $dir.Parent) {
        if ($dir.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw "Reparse-point directory: $($dir.FullName)"
        }
    }
}

function Assert-PlainFile([string] $path) {
    if (![IO.File]::Exists($path)) { throw "Missing file: $path" }
    if ([IO.File]::GetAttributes($path) -band [IO.FileAttributes]::ReparsePoint) {
        throw "Reparse-point file: $path"
    }
}

function Bytes-Sha256([byte[]] $bytes) {
    return [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
}

function Assert-Sha256([string] $path, [string] $expected) {
    Assert-PlainFile $path
    $actual = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -cne $expected) { throw "SHA-256 mismatch: $path (expected $expected, got $actual)" }
}

function Invoke-Child([string] $exe, [string[]] $argv, [string] $log) {
    if ($clock.ElapsedMilliseconds -ge $budgetMs) { throw "480s deadline before $log" }
    $psi = [Diagnostics.ProcessStartInfo]::new($exe)
    $psi.WorkingDirectory = $run
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    foreach ($arg in $argv) { $psi.ArgumentList.Add($arg) }
    foreach ($var in @('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVAC_OPTIONS')) {
        [void] $psi.Environment.Remove($var)
    }
    $psi.Environment['TEMP'] = $temp
    $psi.Environment['TMP'] = $temp
    $proc = [Diagnostics.Process]::Start($psi)
    try {
        $stdout = $proc.StandardOutput.ReadToEndAsync()
        $stderr = $proc.StandardError.ReadToEndAsync()
        $remaining = [Math]::Max(0, $budgetMs - $clock.ElapsedMilliseconds)
        if (!$proc.WaitForExit([int] $remaining)) { throw "480s deadline: $log" }
        $both = [Threading.Tasks.Task]::WhenAll([Threading.Tasks.Task[]] @($stdout, $stderr))
        $remaining = [Math]::Max(0, $budgetMs - $clock.ElapsedMilliseconds)
        if (!$both.Wait([int] $remaining)) { throw "480s output deadline: $log" }
        $outText = $stdout.GetAwaiter().GetResult()
        $errText = $stderr.GetAwaiter().GetResult()
        @("exitCode=$($proc.ExitCode)", 'stdout:', $outText, 'stderr:', $errText) |
            Set-Content -LiteralPath $log -Encoding utf8
        if ($proc.ExitCode -ne 0) { throw "Child exit $($proc.ExitCode): $log" }
        return $outText
    } finally {
        try {
            if (!$proc.HasExited) {
                try { $proc.Kill($true) }
                catch [InvalidOperationException] { if (!$proc.HasExited) { throw } }
                [void] $proc.WaitForExit(5000)
            }
        } finally { $proc.Dispose() }
    }
}

$repo = Full-Path (Split-Path -Parent $PSScriptRoot)
$source = Full-Path $SourceRoot
$jdk = Full-Path $JdkHome
$hbkDirectory = Full-Path $HbkDir
$dependencies = Full-Path $DependenciesDir
$run = Full-Path $WorkDir
if (Test-Path -LiteralPath $run) { throw "WorkDir already exists: $run" }
$parent = [IO.Path]::GetDirectoryName($run)
Assert-PlainDirectory $parent
foreach ($dir in @($repo, $source, $jdk, $hbkDirectory, $dependencies)) {
    Assert-PlainDirectory $dir
    $prefix = $dir.TrimEnd([IO.Path]::DirectorySeparatorChar) + [IO.Path]::DirectorySeparatorChar
    if ($run.Equals($dir, $pathComparison) -or $run.StartsWith($prefix, $pathComparison)) {
        throw "WorkDir must be outside all inputs and the benchmark repository: $run"
    }
}
for ($dir = [IO.DirectoryInfo]::new($parent); $null -ne $dir; $dir = $dir.Parent) {
    if (Test-Path -LiteralPath (Join-Path $dir.FullName '.git')) {
        throw "WorkDir must be outside a Git working tree: $run"
    }
}

$lock = Get-Content -LiteralPath "$PSScriptRoot/inputs.lock.json" -Raw | ConvertFrom-Json
$javac = Join-Path $jdk 'bin/javac.exe'
$java = Join-Path $jdk 'bin/java.exe'
Assert-PlainDirectory (Join-Path $jdk 'bin')
Assert-PlainFile $javac
Assert-PlainFile $java

$runtimeJars = foreach ($jar in $lock.runtime) {
    $path = Join-Path $dependencies $jar.file
    Assert-Sha256 $path $jar.sha256
    $path
}
$lombok = Join-Path $dependencies $lock.processor.file
Assert-Sha256 $lombok $lock.processor.sha256
foreach ($client in $lock.clients) { Assert-Sha256 (Join-Path $PSScriptRoot $client.file) $client.sha256 }

function Assert-Hbk {
    foreach ($inputFile in $lock.hbk) { Assert-Sha256 (Join-Path $hbkDirectory $inputFile.file) $inputFile.sha256 }
}
Assert-Hbk
$hbk = Join-Path $hbkDirectory 'shcntx_ru.hbk'

# Ordinal, slash-delimited manifest paths. Latin1 is a byte-for-byte mapping,
# so replacing CRLF in that representation does not recode binary inputs or strip BOMs.
$src = Join-Path $source 'src'
Assert-PlainDirectory $src
$pending = [Collections.Generic.Stack[string]]::new()
$pending.Push($src)
[string[]] $paths = while ($pending.Count) {
    foreach ($entry in Get-ChildItem -LiteralPath ($pending.Pop()) -Force) {
        if ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw "Reparse point under src: $($entry.FullName)"
        }
        if ($entry.PSIsContainer) { $pending.Push($entry.FullName) }
        else { [IO.Path]::GetRelativePath($source, $entry.FullName).Replace('\', '/') }
    }
}
[Array]::Sort($paths, [StringComparer]::Ordinal)
if ($paths.Count -ne $lock.source.srcFiles) { throw "Unexpected src file count: $($paths.Count)" }
$rawManifest = [Text.StringBuilder]::new()
$lfManifest = [Text.StringBuilder]::new()
$production = [Collections.Generic.Dictionary[string,byte[]]]::new([StringComparer]::Ordinal)
$latin1 = [Text.Encoding]::Latin1
foreach ($path in $paths) {
    $bytes = [IO.File]::ReadAllBytes((Join-Path $source $path))
    $rawHash = Bytes-Sha256 $bytes
    $text = $latin1.GetString($bytes)
    $normalized = $text.Replace("`r`n", "`n")
    $lfHash = if ($text.Equals($normalized, $ordinal)) { $rawHash } else {
        Bytes-Sha256 ($latin1.GetBytes($normalized))
    }
    [void] $rawManifest.Append("$rawHash  $path`n")
    [void] $lfManifest.Append("$lfHash  $path`n")
    if ($path.StartsWith('src/main/java/', $ordinal) -and $path.EndsWith('.java', $ordinal)) {
        $production.Add($path, $bytes)
    }
}
$rawDigest = Bytes-Sha256 ($utf8.GetBytes($rawManifest.ToString()))
$lfDigest = Bytes-Sha256 ($utf8.GetBytes($lfManifest.ToString()))
if ($lfDigest -cne $lock.source.lfManifestSha256) {
    throw "Source manifest SHA-256 mismatch: raw=$rawDigest lf=$lfDigest"
}
if ($production.Count -ne $lock.source.productionJavaFiles) {
    throw "Unexpected production Java file count: $($production.Count)"
}
$sourceMatch = if ($rawDigest -ceq $lock.source.manifestSha256) { 'raw' } else { 'lf-normalized' }
Write-Host "Inputs OK: $($paths.Count) src files, $($production.Count) production Java files, manifest=$sourceMatch"

# New-Item without -Force fails rather than reusing a directory created meanwhile.
New-Item -ItemType Directory -Path $run | Out-Null
$temp = Join-Path $run 'tmp'
$classes = Join-Path $run 'production-classes'
$clients = Join-Path $run 'client-classes'
$productionRoot = Join-Path $run 'production-input'
New-Item -ItemType Directory -Path $temp,$classes,$clients,$productionRoot | Out-Null
$version = Invoke-Child $javac @('-version') "$run/javac-version.log"
if ($version.Trim() -cnotmatch '^javac 21(?:[.+-]|$)') { throw 'Expected javac from JDK 21' }
$version = Invoke-Child $java @('--version') "$run/java-version.log"
if ($version -cnotmatch '^(?:openjdk|java) 21(?:[.+ -]|$)') { throw 'Expected java from JDK 21' }

# Compile only the verified production bytes; do not inherit an ancestor Lombok config.
[IO.File]::WriteAllText("$productionRoot/lombok.config", "config.stopBubbling = true`n", $utf8)
$sourceList = foreach ($path in $paths) {
    if (!$production.ContainsKey($path)) { continue }
    $relative = "production-input/$path"
    $target = Join-Path $run $relative
    [void] [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($target))
    [IO.File]::WriteAllBytes($target, $production[$path])
    '"' + $relative + '"'
}
[IO.File]::WriteAllText("$run/sources.txt", ($sourceList -join "`n") + "`n", $utf8)
$runtimeCp = $runtimeJars -join ';'
$null = Invoke-Child $javac @('-J-Dfile.encoding=UTF-8', "-J-Djava.io.tmpdir=$temp",
    '-encoding', 'UTF-8', '--release', '21', '-cp', "$runtimeCp;$lombok",
    '-processorpath', $lombok, '-d', $classes, '@sources.txt') "$run/javac-production.log"
$clientSources = @($lock.clients | ForEach-Object { Join-Path $PSScriptRoot $_.file })
$null = Invoke-Child $javac (@("-J-Djava.io.tmpdir=$temp", '-encoding', 'UTF-8', '--release', '21',
    '-proc:none', '-cp', "$classes;$runtimeCp", '-d', $clients) + $clientSources) "$run/javac-clients.log"

$clientCp = "$clients;$classes;$runtimeCp"
$common = @('-Xmx4g', "-Djava.io.tmpdir=$temp", '-cp', $clientCp)
$smokeWork = Join-Path $run 'smoke'
$probeWork = Join-Path $run 'probe'
New-Item -ItemType Directory -Path $smokeWork,$probeWork | Out-Null
$out = Invoke-Child $java ($common + @('Smoke', $hbk, $smokeWork)) "$run/smoke.log"
$smoke = [regex]::Match($out.Trim(), '^smoke PASS Optional\.empty bytes=([0-9]+) key=([0-9a-f]{64}) readWithoutHBK=true$')
if (!$smoke.Success -or $smoke.Groups[1].Value -cne [string] $lock.reference.snapshotBytes -or
    $smoke.Groups[2].Value -cne $lock.reference.key) { throw 'Smoke reference mismatch; see smoke.log' }
$key = $smoke.Groups[2].Value
$size = [string] $lock.reference.snapshotBytes
Assert-Sha256 "$smokeWork/smoke.snap" $lock.reference.snapshotSha256
$out = Invoke-Child $java ($common + @('Probe', $hbk, $probeWork, $key)) "$run/probe.log"
if (($out.Trim() -split '\r?\n')[-1] -cne 'PASS: A = A2 = B = C = C2 (exact token equality)') {
    throw 'Probe did not report strict token equality; see probe.log'
}
$snapshot = Join-Path $probeWork 'full.snap'
Assert-Sha256 $snapshot $lock.reference.snapshotSha256
if ($VerifyOnly) {
    Assert-Hbk
    if ($clock.ElapsedMilliseconds -gt $budgetMs) { throw '480s deadline exceeded' }
    'PASS Smoke + Probe (A = A2 = B = C = C2); no measurements' |
        Tee-Object -FilePath "$run/result.log"
    return
}

$csv = Join-Path $run 'samples.csv'
'round,slot,mode,execution,nanos,key,contexts,tables,bytes' | Set-Content -LiteralPath $csv -Encoding ascii
$modes = @('parse', 'fingerprint', 'write', 'read', 'fingerprint_read')
for ($r = 0; $r -lt 5; $r++) {
    for ($s = 0; $s -lt 5; $s++) {
        $mode = $modes[($r + $s) % 5]
        $id = '{0:D2}-{1:D2}-{2}' -f ($r + 1),($s + 1),$mode
        $work = Join-Path $run $id
        $jvmTemp = Join-Path $work 'tmp'
        New-Item -ItemType Directory -Path $jvmTemp | Out-Null
        $out = Invoke-Child $java @('-Xmx4g', "-Djava.io.tmpdir=$jvmTemp",
            '-cp', $clientCp, 'Bench', $mode, $hbk, $snapshot, $work, $key, $size) "$work/jvm.log"
        $lines = @($out.Trim() -split '\r?\n')
        if ($lines.Count -ne 2) { throw "Expected two completed measurements: $id" }
        for ($i = 0; $i -lt 2; $i++) {
            if ($lines[$i] -cnotmatch "^$($i+1),[1-9]\d*,(?:[0-9a-f]{64})?,-?\d+,-?\d+,-?\d+$") {
                throw "Invalid measurement output: $id"
            }
            "$($r+1),$($s+1),$mode,$($lines[$i])" | Add-Content -LiteralPath $csv -Encoding ascii
        }
        Write-Host "$id OK"
    }
}
Assert-Sha256 $snapshot $lock.reference.snapshotSha256
Assert-Hbk

$samples = Import-Csv -LiteralPath $csv
if ($samples.Count -ne 50) { throw 'Expected 50 measurements' }
$summary = foreach ($mode in $modes) {
    foreach ($execution in 1,2) {
        $ns = @($samples | Where-Object { $_.mode -eq $mode -and $_.execution -eq $execution } |
            ForEach-Object { [long] $_.nanos } | Sort-Object)
        if ($ns.Count -ne 5) { throw "Expected five measurements of $mode/$execution" }
        [pscustomobject]@{
            mode = $mode; execution = $execution; n = $ns.Count
            min_ns = $ns[0]; median_ns = $ns[2]; max_ns = $ns[4]
        }
    }
}
$summary | Export-Csv -NoTypeInformation -Encoding ascii -LiteralPath "$run/summary.csv"
$relative = foreach ($execution in 1,2) {
    $parse = ($summary | Where-Object { $_.mode -eq 'parse' -and $_.execution -eq $execution }).median_ns
    $combined = ($summary | Where-Object { $_.mode -eq 'fingerprint_read' -and $_.execution -eq $execution }).median_ns
    $invariant = [Globalization.CultureInfo]::InvariantCulture
    [pscustomobject]@{
        execution = $execution
        parse_over_fingerprint_read = [Math]::Round($parse / $combined, 4).ToString($invariant)
        reduction_percent = [Math]::Round(100 * (1 - $combined / $parse), 2).ToString($invariant)
    }
}
$relative | Export-Csv -NoTypeInformation -Encoding ascii -LiteralPath "$run/relative.csv"
$summary | Format-Table -AutoSize
$relative | Format-Table -AutoSize
if ($clock.ElapsedMilliseconds -gt $budgetMs) { throw '480s deadline exceeded' }
'PASS 25 JVMs / 50 samples' | Tee-Object -FilePath "$run/result.log"
