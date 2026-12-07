# Turns this PC into a Bluetooth scale, so the weigh-in screen can be run against a real radio
# without a scale on the desk. Windows PowerShell 5.1 only (it uses the WinRT projection), on a PC
# whose Bluetooth radio supports the peripheral role.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\scale-emulator.ps1 -Kg 81.45
#
# It publishes the standard Weight Scale Service (0x181D) with Weight Measurement (0x2A9D,
# indicate) and Weight Scale Feature (0x2A9E, read), advertises it as connectable, waits for a
# phone to subscribe, and then indicates the weight once per subscription.
#
#   -Imperial               sets flag bit 0 and sends the weight in 0.01 lb steps
#   -Timestamp              sets flag bit 1 and sends the PC's clock with the weight
#   -BodyComposition        adds the Body Composition service (0x181B) with a body fat figure
#   -BodyFatPercent 22.5    the figure it sends
#   -DelayAfterSubscribe 4  seconds to stand on the scale before it answers
#   -Repeat 3               how many weigh-ins to answer before going quiet
#   -Seconds 240            how long to stay on the air
#
# What it cannot stand in for:
#   - A Xiaomi Mi scale. Windows will broadcast service data, but refuses to put a service list
#     in the same advertisement, and the app's scan filters on the service list.
#   - Anything recognised by its advertised name (Renpho, eufy, Beurer, Sanitas). The phone sees
#     this PC's own name.
#   - A remembered scale across runs. The address is a random one, new each time this starts.
#   - A scale hanging up. Stopping this leaves a link that is already up in place: Windows keeps
#     the connection and the phone hears nothing. To make the phone lose a scale, let it list
#     this PC, stop the script, then pick it. The connect then fails after about 15 seconds.
param(
    [double]$Kg = 81.45,
    [int]$Seconds = 240,
    [int]$DelayAfterSubscribe = 4,
    [int]$Repeat = 1,
    [switch]$Imperial,
    [switch]$Timestamp,
    [switch]$BodyComposition,
    [double]$BodyFatPercent = 22.5,
    [string]$Log = (Join-Path $env:TEMP 'weighttrack-scale-emulator.log')
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Devices.Bluetooth.GenericAttributeProfile.GattServiceProvider, Windows.Devices.Bluetooth, ContentType = WindowsRuntime]
$null = [Windows.Devices.Bluetooth.GenericAttributeProfile.GattLocalCharacteristicParameters, Windows.Devices.Bluetooth, ContentType = WindowsRuntime]
$null = [Windows.Devices.Bluetooth.GenericAttributeProfile.GattServiceProviderAdvertisingParameters, Windows.Devices.Bluetooth, ContentType = WindowsRuntime]
$null = [Windows.Devices.Bluetooth.GenericAttributeProfile.GattClientNotificationResult, Windows.Devices.Bluetooth, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.DataWriter, Windows.Storage.Streams, ContentType = WindowsRuntime]

$asTaskOperation = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
        $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
        $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]

function Wait-Operation($operation, [Type]$resultType) {
    $task = $asTaskOperation.MakeGenericMethod($resultType).Invoke($null, @($operation))
    if (-not $task.Wait(30000)) { throw "Timed out waiting for $($resultType.Name)" }
    $task.Result
}

# To the host and the log, never the pipeline: several functions here return a value.
function Write-Line([string]$text) {
    $line = '{0}  {1}' -f (Get-Date -Format 'HH:mm:ss.fff'), $text
    Add-Content -LiteralPath $Log -Value $line
    Write-Host $line
}

function Get-ShortUuid([int]$id) { [Guid]('{0:x8}-0000-1000-8000-00805f9b34fb' -f $id) }

function ConvertTo-Buffer([byte[]]$bytes) {
    # DataWriter.DetachBuffer comes back as a bare COM object under 5.1 and will not bind to an
    # IBuffer parameter. The managed extension returns something that does.
    [System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions]::AsBuffer($bytes)
}

function ConvertTo-Hex([byte[]]$bytes) { ($bytes | ForEach-Object { $_.ToString('x2') }) -join ' ' }

$properties = [Windows.Devices.Bluetooth.GenericAttributeProfile.GattCharacteristicProperties, Windows.Devices.Bluetooth, ContentType = WindowsRuntime]
$protection = [Windows.Devices.Bluetooth.GenericAttributeProfile.GattProtectionLevel, Windows.Devices.Bluetooth, ContentType = WindowsRuntime]

function New-Service([int]$serviceId) {
    $result = Wait-Operation ([Windows.Devices.Bluetooth.GenericAttributeProfile.GattServiceProvider]::CreateAsync((Get-ShortUuid $serviceId))) `
        ([Windows.Devices.Bluetooth.GenericAttributeProfile.GattServiceProviderResult])
    if ($result.Error -ne 'Success') { throw "Service 0x$($serviceId.ToString('x4')) refused: $($result.Error)" }
    $result.ServiceProvider
}

function Add-Characteristic($provider, [int]$id, $characteristicProperties, [byte[]]$static) {
    $parameters = New-Object Windows.Devices.Bluetooth.GenericAttributeProfile.GattLocalCharacteristicParameters
    $parameters.CharacteristicProperties = $characteristicProperties
    $parameters.ReadProtectionLevel = $protection::Plain
    $parameters.WriteProtectionLevel = $protection::Plain
    if ($static) { $parameters.StaticValue = ConvertTo-Buffer $static }
    $result = Wait-Operation ($provider.Service.CreateCharacteristicAsync((Get-ShortUuid $id), $parameters)) `
        ([Windows.Devices.Bluetooth.GenericAttributeProfile.GattLocalCharacteristicResult])
    if ($result.Error -ne 'Success') { throw "Characteristic 0x$($id.ToString('x4')) refused: $($result.Error)" }
    $result.Characteristic
}

function Send-Frame($characteristic, [byte[]]$bytes, [string]$what) {
    $listType = [System.Collections.Generic.IReadOnlyList[Windows.Devices.Bluetooth.GenericAttributeProfile.GattClientNotificationResult]]
    $results = Wait-Operation ($characteristic.NotifyValueAsync((ConvertTo-Buffer $bytes))) $listType
    $delivered = 0
    foreach ($result in $results) {
        $delivered++
        Write-Line "sent $what [$(ConvertTo-Hex $bytes)] -> status=$($result.Status) protocolError=$($result.ProtocolError) bytes=$($result.BytesSent)"
    }
    if ($delivered -eq 0) { Write-Line "sent $what [$(ConvertTo-Hex $bytes)] -> nobody subscribed" }
}

# Weight Measurement: flags, then the weight in 0.005 kg steps (SI) or 0.01 lb steps (imperial).
function Get-WeightFrame {
    $flags = 0
    if ($Imperial) { $flags = $flags -bor 0x01; $raw = [int][math]::Round(($Kg * 2.2046226218) / 0.01) }
    else { $raw = [int][math]::Round($Kg / 0.005) }
    $bytes = New-Object System.Collections.Generic.List[byte]
    if ($Timestamp) { $flags = $flags -bor 0x02 }
    $bytes.Add([byte]$flags)
    $bytes.Add([byte]($raw -band 0xff)); $bytes.Add([byte](($raw -shr 8) -band 0xff))
    if ($Timestamp) {
        $now = Get-Date
        $bytes.Add([byte]($now.Year -band 0xff)); $bytes.Add([byte](($now.Year -shr 8) -band 0xff))
        $bytes.Add([byte]$now.Month); $bytes.Add([byte]$now.Day)
        $bytes.Add([byte]$now.Hour); $bytes.Add([byte]$now.Minute); $bytes.Add([byte]$now.Second)
    }
    , $bytes.ToArray()
}

# Body Composition Measurement: 16-bit flags, then body fat in 0.1 percent steps. Nothing optional.
function Get-CompositionFrame {
    $fat = [int][math]::Round($BodyFatPercent / 0.1)
    , ([byte[]]@(0x00, 0x00, ($fat -band 0xff), (($fat -shr 8) -band 0xff)))
}

function Get-SubscriberCount($characteristic) {
    # The collection is a bare COM object to 5.1, so .Count prints blank. Unroll it and count.
    @($characteristic.SubscribedClients | ForEach-Object { $_ }).Count
}

Write-Line "---- emulator start: Kg=$Kg Imperial=$Imperial Timestamp=$Timestamp BodyComposition=$BodyComposition Repeat=$Repeat"

$weightService = New-Service 0x181D
$measurement = Add-Characteristic $weightService 0x2A9D $properties::Indicate $null
$null = Add-Characteristic $weightService 0x2A9E $properties::Read ([byte[]]@(0, 0, 0, 0))

$compositionService = $null
$composition = $null
if ($BodyComposition) {
    $compositionService = New-Service 0x181B
    $composition = Add-Characteristic $compositionService 0x2A9C $properties::Indicate $null
    $null = Add-Characteristic $compositionService 0x2A9B $properties::Read ([byte[]]@(0, 0, 0, 0))
}

$advertising = New-Object Windows.Devices.Bluetooth.GenericAttributeProfile.GattServiceProviderAdvertisingParameters
$advertising.IsConnectable = $true
$advertising.IsDiscoverable = $true
$weightService.StartAdvertising($advertising)
if ($compositionService) { $compositionService.StartAdvertising($advertising) }
Start-Sleep -Milliseconds 800
Write-Line "advertising 0x181D: $($weightService.AdvertisementStatus)"
if ($compositionService) { Write-Line "advertising 0x181B: $($compositionService.AdvertisementStatus)" }

$deadline = (Get-Date).AddSeconds($Seconds)
$sent = 0
$lastCount = -1
$lastStatus = ''
$answered = $false
try {
    while ((Get-Date) -lt $deadline) {
        $count = Get-SubscriberCount $measurement
        if ($count -ne $lastCount) {
            Write-Line "weight subscribers: $count"
            $lastCount = $count
            # A new subscriber is a new weigh-in: answer it once.
            if ($count -eq 0) { $answered = $false }
        }
        $status = [string]$weightService.AdvertisementStatus
        if ($status -ne $lastStatus) {
            Write-Line "advertisement status: $status"
            $lastStatus = $status
        }
        if ($count -gt 0 -and -not $answered -and $sent -lt $Repeat) {
            $answered = $true
            Start-Sleep -Seconds $DelayAfterSubscribe
            if ($composition -and (Get-SubscriberCount $composition) -gt 0) {
                Send-Frame $composition (Get-CompositionFrame) 'body composition'
                Start-Sleep -Milliseconds 300
            } elseif ($composition) {
                Write-Line 'body composition has no subscriber'
            }
            Send-Frame $measurement (Get-WeightFrame) 'weight'
            $sent++
        }
        Start-Sleep -Milliseconds 400
    }
} finally {
    $weightService.StopAdvertising()
    if ($compositionService) { $compositionService.StopAdvertising() }
    Write-Line '---- emulator stop'
}
