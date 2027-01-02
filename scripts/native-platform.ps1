# Platform identity shared by the Linux / macOS packaging and acceptance scripts.
function Get-NativePackagePlatform {
    $os = if ($IsLinux) { 'linux' } elseif ($IsMacOS) { 'macos' } else { throw 'Linux and macOS packages are built on their own operating system.' }
    $architecture = [Runtime.InteropServices.RuntimeInformation]::OSArchitecture
    $arch = switch ("$architecture") {
        'X64' { 'x64' }
        'Arm64' { 'arm64' }
        default { throw "Unsupported package architecture: $architecture" }
    }
    return "$os-$arch"
}
