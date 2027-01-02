# Runs the build. When it hangs, this saves what every process was doing under build/reports/hang and fails the build,
# because GitHub stops a job at its time limit without any trace of the cause.
param([int] $TestPart, [double] $LimitMinutes = 30)

$build = Start-Process .\gradlew.bat -ArgumentList 'build', '--continue', "-PtestPart=$TestPart" -NoNewWindow -PassThru
$null = $build.Handle # Without it, PowerShell forgets the exit code.
if ($build.WaitForExit([int] ($LimitMinutes * 60000))) {
    exit $build.ExitCode
}

$report = New-Item -ItemType Directory -Force build\reports\hang
Get-CimInstance Win32_Process | Sort-Object CreationDate |
    Format-List ProcessId, ParentProcessId, CreationDate, WorkingSetSize, CommandLine |
    Out-File "$report\processes.txt" -Width 4000
foreach ($id in (Get-Process java).Id) {
    # The first lists the locks, and the second the virtual threads too. A stuck Java may answer neither.
    $dumps = @(
        Start-Process jcmd -ArgumentList $id, 'Thread.print', '-l' -NoNewWindow -PassThru `
            -RedirectStandardOutput "$report\$id-locks.txt"
        Start-Process jcmd -ArgumentList $id, 'Thread.dump_to_file', "`"$report\$id-threads.txt`"" -NoNewWindow -PassThru
    )
    $dumps | Wait-Process -Timeout 30 -ErrorAction SilentlyContinue
}
Stop-Process -Name java, jcmd, git, git-lfs, sh, bash -Force -ErrorAction SilentlyContinue
Write-Output "::error::The build still ran after $LimitMinutes minutes. The test reports show what it was doing, under hang."
exit 1
