<#
  udp_send.ps1 - fire-and-collect UDP helper for TestMode.hta.

  mshta.exe hosts JScript inside Trident/MSHTML, which has no socket API
  at all - this script is what actually puts a packet on the wire. net.js
  launches it completely hidden via WshShell.Run(cmd, 0, false) (no
  console flash - WshShell.Exec always shows one, which is why this
  doesn't use that instead) and polls the filesystem for -OutFile to
  appear rather than reading a stdout pipe.

  Mirrors TestMode_APP/.res/net.py's send_udp() exactly: sends one
  payload, then collects every reply datagram that arrives before the
  IDLE window elapses. An enveloped "#SS<cmd>" can draw two packets (the
  command's own reply, then the "#SSR" ack); a diffuser-relay command can
  draw an ack then a second-hop reply seconds later - so every time a
  reply actually arrives, the idle window resets for another -TimeoutMs
  of waiting, bounded by -MaxTimeoutMs so a device that just keeps
  talking can't hang the caller forever.

  Result (written to -OutFile, ASCII only, hex-encodes every reply's raw
  bytes so a binary packet - the LED colour-sync 'LK' reply - can't be
  corrupted or mis-split by any text-based delimiter):
    OK
    <replyCount>
    <hex bytes of reply 1>
    <hex bytes of reply 2>
    ...
  or:
    TIMEOUT
    no reply within <n> ms
  or:
    ERROR
    <message>

  Written to "<OutFile>.part" first, then renamed to "<OutFile>" as the
  very last step - so the caller polling for -OutFile to exist never sees
  a half-written result.

  File: udp_send.ps1
  Description: Sends one hex-encoded UDP payload to IP:Port, bound to the
               same fixed port so replies land where this script is
               listening, then collects every reply datagram until an
               idle window (bounded by a hard ceiling) elapses. Writes an
               OK/TIMEOUT/ERROR envelope to -OutFile via an atomic
               .part-then-rename.
  Author: FuzzBC
  Date: 2026-08-27
#>
param(
    [Parameter(Mandatory = $true)][string]$IP,                          # target device's IP address
    [Parameter(Mandatory = $true)][int]$Port,                           # target UDP port (also the port this script binds to for replies)
    # Hex-encoded payload bytes, not raw text - a raw binary payload (any
    # byte 0-255, including 0x00) embedded directly in a Win32 command line
    # gets silently truncated at the first NUL byte (confirmed live: the
    # whole child process invocation fails, no output file, no error - see
    # net.js's toHex()/q() for the encode side). Any opcode whose payload
    # happens to contain a zero byte anywhere - extremely common: a colour
    # channel of 0, id/value of 0, a disabled flag, mode 0, etc. - silently
    # never reached the wire under the old raw-string param. Hex is
    # command-line-safe by construction (only 0-9A-F), so this sidesteps
    # the whole class of bug instead of trying to escape around it.
    [Parameter(Mandatory = $true)][string]$PayloadHex,                  # the frame to send, hex-encoded
    [Parameter(Mandatory = $true)][string]$OutFile,                     # path the result envelope is written to
    [int]$TimeoutMs = 1200,                                             # idle window - resets on every reply received
    [int]$MaxTimeoutMs = 0                                              # hard ceiling regardless of ongoing replies (0 = auto-derive below)
)

$ErrorActionPreference = 'Stop'                                          # make every cmdlet error terminating, so try/catch actually catches them
if ($MaxTimeoutMs -le 0) { $MaxTimeoutMs = [Math]::Max($TimeoutMs * 4, 6000) } # auto-derive a sane hard ceiling when the caller didn't specify one
function Decode-Hex([string]$hex) {
    <#
    .SYNOPSIS
        Decodes a hex string into a byte array.
    .PARAMETER hex
        The hex-encoded string to decode (even length, e.g. "F2010203").
    .OUTPUTS
        [byte[]] the decoded bytes, or an empty array for an empty input string.
    #>
    if ($hex.Length -eq 0) { return [byte[]]@() }                       # empty payload - nothing to decode
    $out = New-Object byte[] ($hex.Length / 2)                          # one output byte per 2 hex characters
    for ($i = 0; $i -lt $out.Length; $i++) { $out[$i] = [Convert]::ToByte($hex.Substring($i * 2, 2), 16) } # decode each 2-char hex pair
    return $out                                                          # hand back the decoded bytes
}
$partFile = "$OutFile.part"                                              # temp path written first, then renamed into place atomically

function Write-Result([string[]]$lines) {
    <#
    .SYNOPSIS
        Atomically writes result lines to the output file.
    .PARAMETER lines
        The lines to write, joined with CRLF and a trailing CRLF.
    .OUTPUTS
        None - writes $partFile then renames it to $OutFile as a side effect.
    #>
    [System.IO.File]::WriteAllText($partFile, (($lines -join "`r`n") + "`r`n"), [System.Text.Encoding]::ASCII) # write the full envelope as ASCII text
    Move-Item -LiteralPath $partFile -Destination $OutFile -Force       # atomic rename - the poller never sees a half-written file
}

try {                                                                    # socket creation can fail (port already in use, etc.)
    # Both firmwares reply to the FIXED port they themselves listen on, not
    # to our ephemeral source port (see net.py's send_udp() docstring for
    # the full reasoning) - bind here so replies land somewhere we're
    # actually listening.
    $udp = New-Object System.Net.Sockets.UdpClient($Port)              # bind to the fixed port so replies can be received
} catch {
    Write-Result @('ERROR', "socket create failed: $($_.Exception.Message)") # report the bind failure
    exit 0                                                              # nothing more to do
}

try {                                                                    # sending can fail (unreachable network, etc.)
    # @() forces array context - a single-element [byte[]] can otherwise
    # get unwrapped to a plain scalar by PowerShell's return-value handling
    # (confirmed live in tcp_send.ps1's case; applied here defensively too).
    $bytes = @(Decode-Hex $PayloadHex)                                  # decode the hex payload into raw bytes
    $udp.Send($bytes, $bytes.Length, $IP, $Port) | Out-Null            # send the datagram to the target
} catch {
    Write-Result @('ERROR', "send failed: $($_.Exception.Message)")    # report the send failure
    $udp.Close()                                                        # release the socket before exiting
    exit 0                                                              # nothing more to do
}

$replies = New-Object System.Collections.Generic.List[byte[]]          # every reply datagram received so far
$hardDeadline = (Get-Date).AddMilliseconds($MaxTimeoutMs)               # absolute ceiling, never extended
$idleDeadline = (Get-Date).AddMilliseconds($TimeoutMs)                  # rolling idle deadline, extended on each reply

while ($true) {                                                          # collect replies until idle or the hard ceiling is hit
    $now = Get-Date                                                     # current time for this iteration's deadline math
    $remain = [Math]::Min(($idleDeadline - $now).TotalMilliseconds, ($hardDeadline - $now).TotalMilliseconds) # time left under whichever deadline is sooner
    if ($remain -le 0) { break }                                        # out of time - stop collecting
    $udp.Client.ReceiveTimeout = [Math]::Max([int]$remain, 1)          # bound this receive attempt to the remaining time (at least 1ms)
    $remoteEP = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0) # placeholder endpoint, filled in by Receive()
    try {                                                                # Receive() throws on timeout
        $recv = $udp.Receive([ref]$remoteEP)                            # block for the next datagram, up to ReceiveTimeout
        $replies.Add($recv)                                             # record it
        $idleDeadline = (Get-Date).AddMilliseconds($TimeoutMs)  # more may still be coming - extend # reset the idle window since something just arrived
    } catch {
        break                                                            # timed out - no more replies arriving
    }
}
$udp.Close()                                                             # release the socket now that we're done listening

if ($replies.Count -eq 0) {                                              # nothing ever arrived
    Write-Result @('TIMEOUT', "no reply within $TimeoutMs ms")         # report the timeout
} else {                                                                  # at least one reply arrived
    $lines = New-Object System.Collections.Generic.List[string]        # accumulates the OK envelope's lines
    $lines.Add('OK')                                                    # status line
    $lines.Add([string]$replies.Count)                                 # reply count line
    foreach ($r in $replies) {                                          # walk every reply datagram
        $sb = New-Object System.Text.StringBuilder                     # accumulates this reply's hex string
        foreach ($b in $r) { [void]$sb.Append($b.ToString('x2')) }     # hex-encode each byte
        $lines.Add($sb.ToString())                                      # add this reply's hex line
    }
    Write-Result $lines.ToArray()                                       # write the complete OK envelope
}
