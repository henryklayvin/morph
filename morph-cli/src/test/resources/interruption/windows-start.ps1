# Test helper of InterruptionTest: starts Java in a console of its own (Start-Process does that unless told
# -NoNewWindow), prints its process id and ends with its exit code.
param(
    [Parameter(Mandatory)] [string] $Java,
    [Parameter(Mandatory)] [string] $ArgumentFile,
    [Parameter(Mandatory)] [string] $Out,
    [Parameter(Mandatory)] [string] $Err
)
$ErrorActionPreference = 'Stop'

Add-Type -Namespace Morph -Name Native -MemberDefinition @'
[DllImport("kernel32.dll")] public static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
'@

# "Ignore Ctrl+C" is inherited by child processes: clear it, or Morph would ignore the signal it is meant to receive.
[void][Morph.Native]::SetConsoleCtrlHandler([IntPtr]::Zero, $false)

$process = Start-Process -FilePath $Java -ArgumentList "`"@$ArgumentFile`"" -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput $Out -RedirectStandardError $Err
$null = $process.Handle # without it, ExitCode is not available after the process ends

[Console]::Out.WriteLine($process.Id)
[Console]::Out.Flush()
$process.WaitForExit()
exit $process.ExitCode
