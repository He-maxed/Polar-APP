<#
.SYNOPSIS
    Publishes the current Google AI Studio export of Polar ECG Clinical to the OC-PC branch.
.DESCRIPTION
    Bumps versionCode/versionName in app/build.gradle.kts, commits the export to the
    OC-PC branch, pushes the branch (GitHub Actions builds/releases the debug APK),
    and creates/pushes a matching v<versionName> tag.
.EXAMPLE
    .\scripts\publish-version.ps1
.EXAMPLE
    .\scripts\publish-version.ps1 -VersionName "1.2" -VersionCode 3
.EXAMPLE
    .\scripts\publish-version.ps1 -DryRun
#>
[CmdletBinding()]
param(
    [string]$VersionName,
    [int]$VersionCode,
    [string]$Branch = 'OC-PC',
    [string]$Remote = 'origin',
    [string]$Message,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$GradleFile = Join-Path $Root 'app\build.gradle.kts'
if (-not (Test-Path $GradleFile)) {
    throw "Could not find $GradleFile. Run this script from the AI Studio project export."
}

function Invoke-Git {
    param([Parameter(Mandatory = $true)][string[]]$Arguments)
    & git @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "git $($Arguments -join ' ') failed with exit code $LASTEXITCODE."
    }
}

# 1. Ensure the repository and target branch exist before modifying version files.
if (-not (Test-Path (Join-Path $Root '.git'))) {
    Write-Host 'Initializing git repository...'
    Invoke-Git @('init', '-b', $Branch)
}

$remotes = @(git remote)
if ($remotes -notcontains $Remote) {
    throw "Remote '$Remote' is not configured. Add it with: git remote add $Remote https://github.com/He-maxed/Polar-APP.git"
}

Invoke-Git @('fetch', $Remote, 'main', '--tags')

$localBranches = @(git branch --format='%(refname:short)')
$remoteBranches = @(git branch -r --format='%(refname:short)')
$hasLocalBranch = $localBranches -contains $Branch
$hasRemoteBranch = $remoteBranches -contains "$Remote/$Branch"
$currentBranch = (git branch --show-current).Trim()
$headExists = [bool](git rev-parse --verify HEAD 2>$null)

if ($currentBranch -ne $Branch) {
    if ($hasLocalBranch) {
        Invoke-Git @('checkout', $Branch)
    } elseif ($hasRemoteBranch) {
        Invoke-Git @('checkout', '-b', $Branch, "$Remote/$Branch")
    } else {
        # Preserve origin/main history so the new branch is based on the published app.
        Invoke-Git @('checkout', '-b', $Branch, "$Remote/main")
    }
} elseif (-not $headExists) {
    # Unborn branch created by git init -b: attach it to the published history
    # without touching the exported files in the working tree.
    if ($hasRemoteBranch) {
        Invoke-Git @('reset', '--soft', "$Remote/$Branch")
    } else {
        Invoke-Git @('reset', '--soft', "$Remote/main")
    }
}

# 2. Compute the next version.
$gradleText = Get-Content -Raw $GradleFile
$codeMatch = [regex]::Match($gradleText, '(?m)^\s*versionCode\s*=\s*(\d+)')
$nameMatch = [regex]::Match($gradleText, '(?m)^\s*versionName\s*=\s*"([^"]+)"')
if (-not $codeMatch.Success -or -not $nameMatch.Success) {
    throw 'Could not read versionCode / versionName from app/build.gradle.kts.'
}

$currentCode = [int]$codeMatch.Groups[1].Value
$currentName = $nameMatch.Groups[1].Value

if (-not $PSBoundParameters.ContainsKey('VersionCode')) {
    $VersionCode = $currentCode + 1
}
if (-not $PSBoundParameters.ContainsKey('VersionName')) {
    $parts = $currentName.Split('.')
    if ($parts.Count -eq 2 -and $parts[0] -match '^\d+$' -and $parts[1] -match '^\d+$') {
        $VersionName = "$($parts[0]).$([int]$parts[1] + 1)"
    } elseif ($parts.Count -eq 3 -and $parts[2] -match '^\d+$') {
        $VersionName = "$($parts[0]).$($parts[1]).$([int]$parts[2] + 1)"
    } else {
        $VersionName = "$currentName.1"
    }
}

$tag = "v$VersionName"
$existingTags = @(git tag --list $tag)
if ($existingTags -contains $tag) {
    throw "Tag '$tag' already exists locally. Choose a new -VersionName."
}
$remoteTagExists = @(git ls-remote --tags $Remote "refs/tags/$tag")
if ($remoteTagExists.Count -gt 0) {
    throw "Tag '$tag' already exists on '$Remote'. Choose a new -VersionName."
}

if (-not $Message) {
    $Message = "chore(release): $tag (versionCode $VersionCode)"
}

Write-Host "Publishing Polar ECG Clinical: $currentName (code $currentCode) -> $VersionName (code $VersionCode) on $Branch"

if ($DryRun) {
    Write-Host '[DryRun] Would update app/build.gradle.kts, commit, push branch and tag:' -ForegroundColor Yellow
    Write-Host "  git commit -m '$Message'"
    Write-Host "  git push $Remote $Branch"
    Write-Host "  git tag -a $tag -m '$tag (versionCode $VersionCode)'"
    Write-Host "  git push $Remote $tag"
    return
}

# 3. Bump the Android version.
$updatedText = [regex]::Replace($gradleText, '(?m)^(\s*versionCode\s*=\s*)\d+', "`${1}$VersionCode", 1)
$updatedText = [regex]::Replace($updatedText, '(?m)^(\s*versionName\s*=\s*")[^"]+(")', "`${1}$VersionName`${2}", 1)
[IO.File]::WriteAllText($GradleFile, $updatedText)

# 4. Commit the complete export and push the branch + version tag.
Invoke-Git @('add', '-A')
# Windows exports drop the POSIX executable bit on gradlew; keep it as on main.
Invoke-Git @('update-index', '--chmod=+x', 'gradlew')
$staged = @(git diff --cached --name-only)
if ($staged.Count -eq 0) {
    throw 'No changes to publish. Update the AI Studio export before running this script.'
}
Invoke-Git @('commit', '-m', $Message)
Invoke-Git @('push', $Remote, $Branch)
Invoke-Git @('tag', '-a', $tag, '-m', "$tag (versionCode $VersionCode)")
Invoke-Git @('push', $Remote, $tag)

Write-Host "Published $tag to $Remote/$Branch. GitHub Actions will build the APK and attach it to the release." -ForegroundColor Green
