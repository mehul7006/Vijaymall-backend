# Vijay Super Mall - turns the master password typed in the installer into the one-way hash the server checks against:
#   pbkdf2:<rounds>:<salt base64>:<hash base64>     (PBKDF2 with SHA-256, the form of MasterPassword.java)
# The password comes in a private temporary file, never on the command line, where every program on the PC could read it.
# The file is deleted straight away. Prints the hash; prints nothing when the file is missing or empty.
param([Parameter(Mandatory = $true)][string]$PasswordFile)
$ErrorActionPreference = "Stop"
if (-not (Test-Path -LiteralPath $PasswordFile)) { return }
try { $password = [IO.File]::ReadAllText($PasswordFile) } finally { Remove-Item -Force -LiteralPath $PasswordFile }
if (-not $password) { return }
$rounds = 600000
$salt = New-Object byte[] 16
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($salt)
$kdf = New-Object Security.Cryptography.Rfc2898DeriveBytes -ArgumentList $password, $salt, $rounds, ([Security.Cryptography.HashAlgorithmName]::SHA256)
"pbkdf2:{0}:{1}:{2}" -f $rounds, [Convert]::ToBase64String($salt), [Convert]::ToBase64String($kdf.GetBytes(32))
