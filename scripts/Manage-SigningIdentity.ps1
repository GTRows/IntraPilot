#Requires -Version 7.4
[CmdletBinding()]
param([switch]$Create)

$ErrorActionPreference = 'Stop'
if (-not $IsWindows) { throw 'Requires Windows user-scoped DPAPI.' }
$owner = [Security.Principal.WindowsIdentity]::GetCurrent().User
$dir = [IO.DirectoryInfo]::new([IO.Path]::Combine(
    [Environment]::GetFolderPath('LocalApplicationData'), 'IntraPilot-Signing'))
if (-not $dir.Exists) {
    if (-not $Create) { throw 'Signing identity has not been created.' }
    $acl = [Security.AccessControl.DirectorySecurity]::new()
    $acl.SetAccessRuleProtection($true, $false)
    $acl.SetOwner($owner)
    $rule = [Security.AccessControl.FileSystemAccessRule]::new(
        $owner, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow')
    $acl.AddAccessRule($rule)
    [IO.FileSystemAclExtensions]::Create($dir, $acl)
}
function Assert-PrivatePath([IO.FileSystemInfo]$Item) {
    $Item.Refresh()
    if (-not $Item.Exists -or ($Item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Missing or redirected signing path.'
    }
    $acl = Get-Acl -LiteralPath $Item.FullName
    if ($acl.GetOwner([Security.Principal.SecurityIdentifier]) -ne $owner) { throw 'Unexpected owner.' }
    foreach ($entry in $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])) {
        if ($entry.AccessControlType -eq 'Allow' -and $entry.IdentityReference -ne $owner) {
            throw 'Unexpected access to signing material.'
        }
    }
}
Assert-PrivatePath $dir
$vault = [IO.FileInfo]::new([IO.Path]::Combine($dir.FullName, 'author.pfx.dpapi'))
$public = [IO.FileInfo]::new([IO.Path]::Combine($dir.FullName, 'chain.crt'))
$scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
$sha = [Security.Cryptography.HashAlgorithmName]::SHA256
$padding = [Security.Cryptography.RSASignaturePadding]::Pkcs1
if (-not $vault.Exists) {
    if (-not $Create -or $public.Exists) { throw 'Missing identity. Never rotate implicitly.' }
    $rsa = [Security.Cryptography.RSA]::Create(4096)
    try {
        $req = [Security.Cryptography.X509Certificates.CertificateRequest]::new(
            'CN=IntraPilot Plugin Signing', $rsa, $sha, $padding)
        $req.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509BasicConstraintsExtension]::new(
            $false, $false, 0, $true))
        $req.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509KeyUsageExtension]::new(
            [Security.Cryptography.X509Certificates.X509KeyUsageFlags]::DigitalSignature, $true))
        $usage = [Security.Cryptography.OidCollection]::new()
        [void]$usage.Add([Security.Cryptography.Oid]::new('1.3.6.1.5.5.7.3.3'))
        $req.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509EnhancedKeyUsageExtension]::new($usage, $false))
        $now = [DateTimeOffset]::UtcNow
        $created = $req.CreateSelfSigned($now.AddMinutes(-5), $now.AddYears(3))
        $bytes = $created.Export([Security.Cryptography.X509Certificates.X509ContentType]::Pfx)
        $sealed = [Security.Cryptography.ProtectedData]::Protect($bytes, $null, $scope)
        $file = $vault.Open([IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { $file.Write($sealed, 0, $sealed.Length); $file.Flush($true) } finally { $file.Dispose() }
    } finally {
        if ($bytes) { [Array]::Clear($bytes, 0, $bytes.Length) }
        if ($created) { $created.Dispose() }
        $rsa.Dispose()
    }
}
Assert-PrivatePath $vault
$bytes = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($vault.FullName), $null, $scope)
try {
    $cert = [Security.Cryptography.X509Certificates.X509Certificate2]::new(
        $bytes, [string]::Empty, [Security.Cryptography.X509Certificates.X509KeyStorageFlags]::EphemeralKeySet)
    if ($cert.NotBefore -gt (Get-Date) -or $cert.NotAfter -le (Get-Date)) { throw 'Certificate outside validity period.' }
    $priv = [Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($cert)
    $pub = [Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPublicKey($cert)
    $challenge = [Security.Cryptography.RandomNumberGenerator]::GetBytes(48)
    if (-not $pub.VerifyData($challenge, $priv.SignData($challenge, $sha, $padding), $sha, $padding)) {
        throw 'Signing key does not match certificate.'
    }
    if (-not $public.Exists -and $Create) {
        $file = $public.Open([IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { $file.Write([Text.Encoding]::ASCII.GetBytes($cert.ExportCertificatePem())) } finally { $file.Dispose() }
    }
    Assert-PrivatePath $public
    if ([IO.File]::ReadAllText($public.FullName) -cne $cert.ExportCertificatePem()) { throw 'Certificate mismatch.' }
    [pscustomobject]@{
        Certificate = $public.FullName
        Sha256 = $cert.GetCertHashString($sha)
        Expires = $cert.NotAfter.ToUniversalTime().ToString('o')
        KeyBits = $pub.KeySize
        Storage = 'CurrentUser DPAPI'
        PairVerified = $true
    } | ConvertTo-Json
} finally {
    [Array]::Clear($bytes, 0, $bytes.Length)
    if ($priv) { $priv.Dispose() }
    if ($pub) { $pub.Dispose() }
    if ($cert) { $cert.Dispose() }
}
