<#
  tcp_send.ps1 - one-shot Telnet/TCP line sender for TestMode.hta.

  Opens a TCP connection (the diffuser's Serial/Telnet console, default
  port 23), writes -PayloadHex (decoded) as one CRLF-terminated line, then
  collects whatever text arrives. -TimeoutMs is an IDLE window, not one
  fixed deadline - it resets on every chunk received, bounded by
  -MaxTimeoutMs, same "keeps waiting as long as data keeps coming, only
  gives up after real silence" pattern udp_send.ps1 already uses for
  multi-packet UDP bursts. A long console reply (a full debug dump, a
  long history listing) can arrive as several separate TCP writes with
  small gaps between them - a flat deadline from the start could cut it
  off mid-transfer even while the device was still actively sending.

  Launched hidden via WshShell.Run() and writes its result to -OutFile
  (see udp_send.ps1's header for the full reasoning and the
  "<OutFile>.part" -> "<OutFile>" rename-on-completion protocol).

  Result:
    OK
    1
    <hex bytes of the whole reply, trimmed>
  or:
    TIMEOUT
    no reply within <n> ms
  or:
    ERROR
    <message>

  File: tcp_send.ps1
  Description: Opens a TCP connection to IP:Port, writes one
               hex-decoded, CRLF-terminated line, then collects reply
               bytes until an idle window (bounded by a hard ceiling)
               elapses. Trims leading/trailing whitespace, hex-encodes
               the result, and writes an OK/TIMEOUT/ERROR envelope to
               -OutFile via an atomic .part-then-rename.
  Author: FuzzBC
  Date: 2026-08-27
#>
param(
    [Parameter(Mandatory = $true)][string]$IP,                          # target device's IP address
    [Parameter(Mandatory = $true)][int]$Port,                           # target TCP port (Telnet console, default 23)
    # Hex-encoded, not raw text - see udp_send.ps1's -PayloadHex comment.
    # Console commands here are normally plain ASCII, but the raw-send box
    # can contain anything, so this gets the same safe treatment.
    [Parameter(Mandatory = $true)][string]$PayloadHex,                  # the line to send, hex-encoded (CRLF appended by this script)
    [Parameter(Mandatory = $true)][string]$OutFile,                     # path the result envelope is written to
    [int]$TimeoutMs = 1500,                                             # idle window - resets on every chunk received
    [int]$MaxTimeoutMs = 0                                              # hard ceiling regardless of ongoing data (0 = auto-derive below)
)

$ErrorActionPreference = 'Stop'                                          # make every cmdlet error terminating, so try/catch actually catches them
if ($MaxTimeoutMs -le 0) { $MaxTimeoutMs = [Math]::Max($TimeoutMs * 4, 6000) } # auto-derive a sane hard ceiling when the caller didn't specify one
function Decode-Hex([string]$hex) {
    <#
    .SYNOPSIS
        Decodes a hex string into a byte array.
    .PARAMETER hex
        The hex-encoded string to decode (even length).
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

try {                                                                    # connecting can fail (refused, timeout, unreachable)
    $client = New-Object System.Net.Sockets.TcpClient                  # the TCP client used for this one call
    $connectTask = $client.ConnectAsync($IP, $Port)                    # start an async connect so it can be bounded by a timeout
    if (-not $connectTask.Wait($TimeoutMs)) {                          # the connect didn't complete within the idle-window budget
        Write-Result @('TIMEOUT', "connect timed out after $TimeoutMs ms") # report the connect timeout
        exit 0                                                          # nothing more to do
    }
} catch {
    Write-Result @('ERROR', "connect failed: $($_.Exception.Message)") # report the connect failure
    exit 0                                                              # nothing more to do
}

try {                                                                    # writing/reading the stream can fail mid-flight
    $stream = $client.GetStream()                                      # the underlying network stream
    # A single-element [byte[]] can get unwrapped to a plain scalar by
    # PowerShell's return-value handling (confirmed live: "S" -> a 1-byte
    # payload - broke the `+` concatenation below with a bizarre
    # op_Addition error) - build the CRLF-terminated line explicitly
    # instead of relying on array-plus-array to always stay array-shaped.
    $payloadBytes = @(Decode-Hex $PayloadHex)                          # decode the hex payload into raw bytes
    $lineBytes = New-Object byte[] ($payloadBytes.Length + 2)          # room for the payload plus a trailing CRLF
    if ($payloadBytes.Length -gt 0) { [System.Array]::Copy($payloadBytes, $lineBytes, $payloadBytes.Length) } # copy the payload bytes in, if any
    $lineBytes[$payloadBytes.Length] = 13                               # CR
    $lineBytes[$payloadBytes.Length + 1] = 10                           # LF
    $stream.Write($lineBytes, 0, $lineBytes.Length)                    # send the CRLF-terminated line
    $stream.Flush()                                                     # ensure it's actually sent, not buffered

    $buf = New-Object byte[] 4096                                       # scratch read buffer
    $ms = New-Object System.IO.MemoryStream                            # accumulates every byte received
    # See the file header - $lastActivity resets on every chunk so this is
    # an idle timeout, $hardDeadline is the real ceiling.
    $now = Get-Date                                                     # starting reference time
    $lastActivity = $now                                                # timestamp of the most recent byte received
    $hardDeadline = $now.AddMilliseconds($MaxTimeoutMs)                # absolute ceiling, never extended
    while ((Get-Date) -lt $hardDeadline -and ((Get-Date) - $lastActivity).TotalMilliseconds -lt $TimeoutMs) { # loop while under the hard ceiling AND still within the idle window
        if ($stream.DataAvailable) {                                    # bytes are ready to read right now
            $n = $stream.Read($buf, 0, $buf.Length)                    # read whatever's currently available
            if ($n -gt 0) { $ms.Write($buf, 0, $n); $lastActivity = Get-Date } # accumulate it and reset the idle window
        } else {                                                        # nothing available this instant
            Start-Sleep -Milliseconds 60                                # brief poll delay to avoid busy-looping
        }
    }
    $client.Close()                                                     # release the connection now that we're done reading
} catch {
    Write-Result @('ERROR', "$($_.Exception.Message)")                 # report whatever went wrong mid-transfer
    exit 0                                                              # nothing more to do
}

$allBytes = $ms.ToArray()                                                # every byte accumulated during the read loop
# Trim leading/trailing whitespace/CRLF the same way net.py's .strip() does,
# without disturbing anything in the middle of a multi-line console reply.
$start = 0                                                               # first non-whitespace byte index, found below
$end = $allBytes.Length - 1                                             # last non-whitespace byte index, found below
while ($start -le $end -and ($allBytes[$start] -eq 13 -or $allBytes[$start] -eq 10 -or $allBytes[$start] -eq 32 -or $allBytes[$start] -eq 9)) { $start++ } # skip leading CR/LF/space/tab
while ($end -ge $start -and ($allBytes[$end] -eq 13 -or $allBytes[$end] -eq 10 -or $allBytes[$end] -eq 32 -or $allBytes[$end] -eq 9)) { $end-- } # skip trailing CR/LF/space/tab

if ($end -lt $start) {                                                  # nothing but whitespace (or nothing at all) was received
    Write-Result @('TIMEOUT', "no reply within $TimeoutMs ms")         # report the timeout
} else {                                                                  # real content was received
    $trimmed = $allBytes[$start..$end]                                  # the trimmed byte range
    $sb = New-Object System.Text.StringBuilder                         # accumulates the hex-encoded result
    foreach ($b in $trimmed) { [void]$sb.Append($b.ToString('x2')) }   # hex-encode each byte
    Write-Result @('OK', '1', $sb.ToString())                          # write the complete OK envelope
}
