# Test helper of InterruptionTest: presses Ctrl+C in the console of one process.
param([Parameter(Mandatory)] [int] $ProcessId)
$ErrorActionPreference = 'Stop'

Add-Type -Namespace Morph -Name Native -MemberDefinition @'
[DllImport("kernel32.dll")] public static extern bool FreeConsole();
[DllImport("kernel32.dll")] public static extern bool AttachConsole(uint processId);
[DllImport("kernel32.dll")] public static extern uint GetConsoleProcessList(uint[] processIds, uint count);
[DllImport("kernel32.dll")] public static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
[DllImport("kernel32.dll")] public static extern bool GenerateConsoleCtrlEvent(uint controlEvent, uint processGroup);
'@

[void][Morph.Native]::FreeConsole()
if (-not [Morph.Native]::AttachConsole($ProcessId)) { exit 2 }

# The event reaches everything attached to the console. Only the target, the conversions it started and this script
# may be there; otherwise the build that runs the tests could be interrupted instead.
$attached = New-Object uint32[] 64
$count = [Morph.Native]::GetConsoleProcessList($attached, 64)
if ($count -lt 2 -or $count -gt 64) { exit 3 }
# Who started whom, read after the list so that it covers every process in it.
$parents = @{}
Get-CimInstance Win32_Process | ForEach-Object { $parents[[uint32]$_.ProcessId] = [uint32]$_.ParentProcessId }
foreach ($id in $attached[0..($count - 1)]) {
    if ($id -eq $PID -or -not $parents.ContainsKey($id)) { continue } # gone in the meantime
    $ancestor = $id
    for ($depth = 0; $depth -lt 8 -and $ancestor -and $ancestor -ne $ProcessId; $depth++) {
        $ancestor = $parents[$ancestor]
    }
    if ($ancestor -ne $ProcessId) { exit 3 }
}

[void][Morph.Native]::SetConsoleCtrlHandler([IntPtr]::Zero, $true) # this script must survive its own signal
if (-not [Morph.Native]::GenerateConsoleCtrlEvent(0, 0)) { exit 4 }
Start-Sleep -Milliseconds 300 # the event is delivered asynchronously; leave the console only afterwards
exit 0
