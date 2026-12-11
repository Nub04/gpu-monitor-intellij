# Test seam for CollectorWindowsTest: pasted into a copy of gpu-collector.ps1
# right after $ErrorActionPreference, once $script:FxPath and the $script:FxNo*
# switches are set. The collector's DXGI, D3DKMT, WMI and counter calls are
# then replaced with the Get-Fx* functions below, so the adapter list comes
# from a fixture in this folder instead of the machine running the test.
$script:Fx = Get-Content -Raw -LiteralPath $script:FxPath | ConvertFrom-Json

function ConvertFrom-FxLuid([string]$k) {
    $p = $k -split '_'
    return ([long][Convert]::ToUInt32($p[0], 16) -shl 32) -bor [long][Convert]::ToUInt32($p[1], 16)
}

# Same row shape as [DxgiEnum]::GetAdapters().
function Get-FxDxgi {
    $rows = New-Object System.Collections.Generic.List[object]
    if ($script:FxNoDxgi) { return ,$rows }
    foreach ($d in @($script:Fx.dxgi)) {
        $rows.Add([object[]]@(
            [string]$d.name, [uint32]$d.vendorId,
            ([long]$d.dedicatedMB * 1MB), ([long]$d.sharedMB * 1MB),
            (ConvertFrom-FxLuid $d.luidKey), [uint32]$d.flags,
            [uint32]$d.deviceId, [uint32]$d.subSysId, [uint32]$d.revision))
    }
    return ,$rows
}

# Same row shape as [KmtEnum]::GetAdapterTypes(). A fixture with "kmt": null
# stands for a machine where the D3DKMT calls failed outright; a row with a
# "status" for one where the per-adapter query failed.
function Get-FxKmt {
    $rows = New-Object System.Collections.Generic.List[object]
    if ($script:FxNoKmt -or $null -eq $script:Fx.kmt) { return ,$rows }
    foreach ($k in @($script:Fx.kmt)) {
        $st = 0
        if ($null -ne $k.status) { $st = [int]$k.status }
        $rows.Add([object[]]@((ConvertFrom-FxLuid $k.luidKey), [Convert]::ToUInt32([string]$k.type, 16), $st))
    }
    return ,$rows
}

# Stands in for Get-CimInstance Win32_VideoController.
function Get-FxWmi {
    if ($script:FxNoWmi) { return }
    foreach ($w in @($script:Fx.wmi)) {
        if ($null -eq $w) { continue }
        [pscustomobject]@{ Name = $w.name; PNPDeviceID = $w.pnp; DriverVersion = $w.driver }
    }
}

# Stands in for one Get-Counter sample.
function Get-FxCounter {
    $s = @(foreach ($x in @($script:Fx.samples)) {
        if ($null -eq $x) { continue }
        [pscustomobject]@{ Path = $x.path; InstanceName = $x.instance; CookedValue = [double]$x.value }
    })
    return [pscustomobject]@{ CounterSamples = $s }
}
