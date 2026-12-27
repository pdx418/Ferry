#requires -Version 7.2
<#
  正式签名只在 Windows 本机进行。Gradle 只构建未签名 APK，密码不会传给 Gradle。
  Build 永远不会创建或替换签名密钥。Init 和 Restore 只接受全新的外部目录。
  备份与恢复方法见 docs/release.md。
#>
[CmdletBinding()]
param(
    [ValidateSet('Init', 'Build', 'Check', 'Backup', 'Restore')]
    [string]$Action = 'Build',
    [Parameter(Mandatory)][string]$KeyDirectory,
    [string]$BackupFile,
    [SecureString]$RecoveryPassword,
    [string]$Gradle = (Join-Path $PSScriptRoot '..\gradlew.bat')
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
if (-not $IsWindows) { throw '此签名工具使用 Windows 当前账户加密，请使用 Windows PowerShell 7。' }
if (!$env:JAVA_HOME) { throw '请先为当前进程设置 JAVA_HOME。' }
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$aliasName = 'ferry-release'
$keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'

function Get-ExternalPath([string]$Path) {
    if (![IO.Path]::IsPathFullyQualified($Path)) { throw '密钥和备份请使用项目外的绝对路径。' }
    $full = [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetFullPath($Path))
    $project = [IO.Directory]::GetParent($root).FullName
    if ($full -eq $project -or $full.StartsWith($project + '\', [StringComparison]::OrdinalIgnoreCase)) {
        throw '密钥和离线备份不能写入 Ferry 工程。'
    }
    return $full
}

# 只给启动的签名工具传递密码，避免写进记录、命令行和其他子进程。
function Invoke-KeyToolProcess([string]$Executable, [string[]]$Arguments, [hashtable]$Secrets) {
    $start = [Diagnostics.ProcessStartInfo]::new($Executable)
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.RedirectStandardInput = $true
    foreach ($arg in $Arguments) { $start.ArgumentList.Add($arg) }
    foreach ($name in $Secrets.Keys) { $start.Environment[$name] = $Secrets[$name] }
    $child = [Diagnostics.Process]::Start($start)
    try {
        $child.StandardInput.Close()
        $output = $child.StandardOutput.ReadToEndAsync()
        $errorText = $child.StandardError.ReadToEndAsync()
        $child.WaitForExit()
        if ($child.ExitCode -ne 0) {
            $message = $errorText.Result + ' ' + $output.Result
            foreach ($value in $Secrets.Values) { $message = $message.Replace($value, '[hidden]') }
            throw "签名工具执行失败。$message"
        }
        return $output.Result
    } finally { $child.Dispose() }
}

function Get-CertificateDigest([string]$File, [string]$Password) {
    $info = Invoke-KeyToolProcess $keytool @(
        '-J-Duser.language=en','-list','-v','-storetype','PKCS12','-keystore',$File,
        '-alias',$aliasName,'-storepass:env','FERRY_PASS'
    ) @{ FERRY_PASS = $Password }
    if ($info -notmatch 'PrivateKeyEntry' -or $info -notmatch 'SHA256:\s*([A-F0-9:]{95})') {
        throw '无法确认 Ferry 签名证书。'
    }
    return $Matches[1].Replace(':','').ToUpperInvariant()
}

function Copy-EncryptedKey([string]$Source, [string]$Target, [string]$FromPassword, [string]$ToPassword) {
    if (Test-Path -LiteralPath $Target) { throw '拒绝覆盖已有密钥或备份。' }
    $null = Invoke-KeyToolProcess $keytool @(
        '-importkeystore','-noprompt','-srckeystore',$Source,'-srcstoretype','PKCS12',
        '-srcalias',$aliasName,'-srcstorepass:env','FERRY_SRC_PASS',
        '-destkeystore',$Target,'-deststoretype','PKCS12','-destalias',$aliasName,
        '-deststorepass:env','FERRY_DEST_PASS','-destkeypass:env','FERRY_DEST_PASS'
    ) @{ FERRY_SRC_PASS = $FromPassword; FERRY_DEST_PASS = $ToPassword }
}

function Read-RecoverySecret {
    $secret = $RecoveryPassword
    if (!$secret) { $secret = Read-Host '离线备份口令（至少 16 位，使用英文、数字或半角符号）' -AsSecureString }
    $text = [Net.NetworkCredential]::new('', $secret).Password
    if ($text.Length -lt 16 -or $text -match '[^\x21-\x7E]') {
        throw '请使用至少 16 位英文、数字或半角符号，不含空格，确保 JDK 17 能在不同系统上恢复。'
    }
    if ($Action -eq 'Backup' -and !$RecoveryPassword) {
        $again = Read-Host '再次输入备份口令' -AsSecureString
        if ([Net.NetworkCredential]::new('', $again).Password -cne $text) { throw '两次口令不一致。' }
    }
    return $text
}

$dir = Get-ExternalPath $KeyDirectory
$store = Join-Path $dir 'ferry-release.p12'
$protected = Join-Path $dir 'password.dpapi'
$digest = Join-Path $dir 'certificate.sha256'
$userScope = [Security.Cryptography.DataProtectionScope]::CurrentUser
if ($Action -in 'Backup', 'Restore') {
    if (!$BackupFile) { throw '请指定 -BackupFile。' }
    $BackupFile = Get-ExternalPath $BackupFile
    if ($BackupFile.StartsWith($dir + '\', [StringComparison]::OrdinalIgnoreCase)) {
        throw '离线备份请放在签名目录以外。'
    }
    if ($Action -eq 'Backup' -and (Test-Path -LiteralPath $BackupFile)) { throw '备份已存在，拒绝覆盖。' }
}

if ($Action -in 'Init', 'Restore') {
    if (Test-Path -LiteralPath $dir) { throw '目标已存在。初始化或恢复需要一个新目录。' }
    if ($Action -eq 'Restore') {
        $recovery = Read-RecoverySecret
        $expected = Get-CertificateDigest $BackupFile $recovery
    }
    # 只限制本次新建的目录，父目录和其他项目的访问权限不变。
    $acl = [Security.AccessControl.DirectorySecurity]::new()
    $acl.SetAccessRuleProtection($true, $false)
    $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
        [Security.Principal.WindowsIdentity]::GetCurrent().User, 'FullControl',
        'ContainerInherit, ObjectInherit', 'None', 'Allow'
    ))
    [IO.FileSystemAclExtensions]::Create([IO.DirectoryInfo]::new($dir), $acl)
    $random = [Security.Cryptography.RandomNumberGenerator]::GetBytes(32)
    $password = [Convert]::ToBase64String($random)
    [IO.File]::WriteAllBytes($protected, [Security.Cryptography.ProtectedData]::Protect($random, $null, $userScope))
    if ($Action -eq 'Init') {
        $null = Invoke-KeyToolProcess $keytool @(
            '-genkeypair','-storetype','PKCS12','-keystore',$store,'-alias',$aliasName,
            '-storepass:env','FERRY_PASS','-dname','CN=Ferry Android Release',
            '-keyalg','RSA','-keysize','3072','-sigalg','SHA256withRSA','-validity','20000'
        ) @{ FERRY_PASS = $password }
    } else {
        Copy-EncryptedKey $BackupFile $store $recovery $password
    }
    $actual = Get-CertificateDigest $store $password
    if ($Action -eq 'Restore' -and $actual -ne $expected) { throw '恢复后证书指纹不符。' }
    [IO.File]::WriteAllText($digest, $actual)
    Write-Output "Ferry 证书 SHA-256  $actual"
    return
}

foreach ($required in $store, $protected, $digest) {
    if (!(Test-Path -LiteralPath $required -PathType Leaf)) { throw '签名目录不完整，不会自动生成或改用调试签名。' }
}
if ($Action -eq 'Build') {
    if (!$env:ANDROID_HOME) { throw '请先为当前进程设置 ANDROID_HOME。' }
    $signer = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0\lib\apksigner.jar'
    Push-Location -LiteralPath $root
    try {
        & $Gradle --offline --console=plain :app:assembleRelease
        if ($LASTEXITCODE -ne 0) { throw '安卓 Release 构建失败。' }
    } finally { Pop-Location }
    $release = Join-Path $root 'app\build\outputs\apk\release'
    $unsigned = Join-Path $release 'app-release-unsigned.apk'
    $archive = [IO.Compression.ZipFile]::OpenRead($unsigned)
    try {
        if ($archive.Entries.FullName -match '(?i)\.(p12|pfx|jks|keystore|key|pem|dpapi)$') {
            throw 'APK 含有密钥文件，已停止签名。'
        }
    } finally { $archive.Dispose() }
}

$password = [Convert]::ToBase64String(
    [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($protected), $null, $userScope)
)
$expected = [IO.File]::ReadAllText($digest).Trim()
if ((Get-CertificateDigest $store $password) -ne $expected) { throw '签名证书指纹已变化。' }
if ($Action -eq 'Backup') {
    $recovery = Read-RecoverySecret
    Copy-EncryptedKey $store $BackupFile $password $recovery
    if ((Get-CertificateDigest $BackupFile $recovery) -ne $expected) { throw '备份证书不匹配。' }
    Write-Output "离线备份已验证  $BackupFile"
} elseif ($Action -eq 'Build') {
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
    $signed = Join-Path $release 'app-release.apk'
    $null = Invoke-KeyToolProcess $java @(
        '-jar',$signer,'sign','--ks',$store,'--ks-type','PKCS12','--ks-key-alias',$aliasName,
        '--ks-pass','env:FERRY_PASS','--v4-signing-enabled','false','--out',$signed,$unsigned
    ) @{ FERRY_PASS = $password }
    $verified = Invoke-KeyToolProcess $java @('-jar',$signer,'verify','--print-certs',$signed) @{}
    if ($verified -notmatch 'Signer #1 certificate SHA-256 digest: ([A-F0-9]{64})' -or $Matches[1] -ne $expected) {
        throw 'APK 签名校验失败。'
    }
    Write-Output "已签名并校验  $signed"
}
Write-Output "Ferry 证书 SHA-256  $expected"
