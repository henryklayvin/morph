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

# The event reaches everything attached to the console. Only the target and this script may be there; otherwise
# the build that runs the tests could be interrupted instead.
$attached = [Morph.Native]::GetConsoleProcessList((New-Object uint32[] 16), 16)
if ($attached -ne 2) { exit 3 }

[void][Morph.Native]::SetConsoleCtrlHandler([IntPtr]::Zero, $true) # this script must survive its own signal
if (-not [Morph.Native]::GenerateConsoleCtrlEvent(0, 0)) { exit 4 }
Start-Sleep -Milliseconds 300 # the event is delivered asynchronously; leave the console only afterwards
exit 0
