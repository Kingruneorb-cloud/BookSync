# Rewrites an audio file as 16 kHz mono WAV (or, with -Kind m4a, ordinary AAC) with Windows' own decoders.
# Used by transcribe.py for the formats FFmpeg cannot read (xHE-AAC audiobooks): Windows 11 can.
#   powershell -NoProfile -ExecutionPolicy Bypass -File windows_decode.ps1 -In <file> -Out <file.wav> [-Kind wav|m4a]
param([Parameter(Mandatory = $true)][string]$In, [Parameter(Mandatory = $true)][string]$Out, [string]$Kind = "wav")
$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.Runtime.WindowsRuntime
[void][Windows.Storage.StorageFile, Windows.Storage, ContentType = WindowsRuntime]
[void][Windows.Storage.StorageFolder, Windows.Storage, ContentType = WindowsRuntime]
[void][Windows.Media.Transcoding.MediaTranscoder, Windows.Media.Transcoding, ContentType = WindowsRuntime]
[void][Windows.Media.MediaProperties.MediaEncodingProfile, Windows.Media.MediaProperties, ContentType = WindowsRuntime]

# Windows' answers come as "operations"; these turn one into a plain wait-and-return.
$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq "AsTask" -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' } | Select-Object -First 1
$asTaskProgress = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq "AsTask" -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncActionWithProgress`1' } | Select-Object -First 1
function Await($op, [Type]$type) {
    $task = $asTask.MakeGenericMethod($type).Invoke($null, @($op))
    $task.Wait()
    $task.Result
}

$In = (Resolve-Path -LiteralPath $In).Path
$outDir = Split-Path -Parent ([IO.Path]::GetFullPath($Out))
$outName = Split-Path -Leaf $Out

$source = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($In)) ([Windows.Storage.StorageFile])
$folder = Await ([Windows.Storage.StorageFolder]::GetFolderFromPathAsync($outDir)) ([Windows.Storage.StorageFolder])
$dest = Await ($folder.CreateFileAsync($outName, [Windows.Storage.CreationCollisionOption]::ReplaceExisting)) ([Windows.Storage.StorageFile])

$quality = [Windows.Media.MediaProperties.AudioEncodingQuality]
if ($Kind -eq "m4a") {
    # ordinary AAC, for books too long for one WAV file
    $profile = [Windows.Media.MediaProperties.MediaEncodingProfile]::CreateM4a($quality::Medium)
} else {
    $profile = [Windows.Media.MediaProperties.MediaEncodingProfile]::CreateWav($quality::Low)
    $profile.Audio.SampleRate = 16000
    $profile.Audio.ChannelCount = 1
    $profile.Audio.BitsPerSample = 16
}

$transcoder = New-Object Windows.Media.Transcoding.MediaTranscoder
$transcoder.HardwareAccelerationEnabled = $false
$plan = Await ($transcoder.PrepareFileTranscodeAsync($source, $dest, $profile)) ([Windows.Media.Transcoding.PrepareTranscodeResult])
if (-not $plan.CanTranscode) {
    [Console]::Error.WriteLine("Windows cannot read this file: $($plan.FailureReason)")
    exit 2
}
$task = $asTaskProgress.MakeGenericMethod([double]).Invoke($null, @($plan.TranscodeAsync()))
$task.Wait()
exit 0
