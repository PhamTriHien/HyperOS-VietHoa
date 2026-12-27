param(
    [string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot),
    [string]$MtzAssetPath = "C:\HyperOS_Theme_VH\build\HyperOS_Stock_Full_VH.mtz",
    [string]$OutApkDir = "C:\HyperOS_Theme_VH\build",
    [string]$SdkRoot,
    [string]$JavaHome,
    [string]$KeyStore
)

$ErrorActionPreference = "Stop"

function Resolve-SdkRoot {
    param([string]$Explicit)
    $candidates = @(
        @($Explicit, $env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, (Join-Path $env:LOCALAPPDATA "Android\Sdk")) |
            Where-Object { $_ -and (Test-Path $_) }
    )
    if ($candidates.Count -eq 0) {
        throw "Android SDK not found."
    }
    return (Resolve-Path $candidates[0]).Path
}

function Resolve-JavaHome {
    param([string]$Explicit)
    $candidates = @(
        @(
            $Explicit,
            "C:\Program Files\Microsoft\jdk-21.0.12.101-hotspot",
            "C:\Program Files\Java\jdk-25.0.4",
            "C:\Program Files\Android\Android Studio\jbr",
            $env:JAVA_HOME
        ) | Where-Object { $_ -and (Test-Path (Join-Path $_ "bin\javac.exe")) }
    )
    if ($candidates.Count -eq 0) {
        throw "JDK not found."
    }
    return (Resolve-Path $candidates[0]).Path
}

function Invoke-Tool {
    param([string]$FilePath, [string[]]$Arguments)
    & $FilePath @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Command failed ($LASTEXITCODE): $FilePath $($Arguments -join ' ')"
    }
}

function Ensure-AndroidLibs {
    param([string]$LibsDir)
    New-Item -ItemType Directory -Force -Path $LibsDir | Out-Null
    $shizukuItems = @(
        @{name = "shizuku-api"; url = "https://repo1.maven.org/maven2/dev/rikka/shizuku/api/13.1.5/api-13.1.5.aar"},
        @{name = "shizuku-provider"; url = "https://repo1.maven.org/maven2/dev/rikka/shizuku/provider/13.1.5/provider-13.1.5.aar"},
        @{name = "shizuku-aidl"; url = "https://repo1.maven.org/maven2/dev/rikka/shizuku/aidl/13.1.5/aidl-13.1.5.aar"},
        @{name = "shizuku-shared"; url = "https://repo1.maven.org/maven2/dev/rikka/shizuku/shared/13.1.5/shared-13.1.5.aar"}
    )
    foreach ($it in $shizukuItems) {
        $jarPath = Join-Path $LibsDir "$($it.name).jar"
        if (-not (Test-Path $jarPath)) {
            $tmpAar = Join-Path $env:TEMP "$($it.name)-13.1.5.aar"
            Write-Host "Downloading $($it.name)..."
            Invoke-WebRequest -Uri $it.url -OutFile $tmpAar -UseBasicParsing
            python -c "import zipfile; z=zipfile.ZipFile(r'$tmpAar'); open(r'$jarPath','wb').write(z.read('classes.jar'))"
            Remove-Item -Force $tmpAar -ErrorAction SilentlyContinue
        }
    }
    $annJar = Join-Path $LibsDir "androidx-annotation.jar"
    if (-not (Test-Path $annJar)) {
        Write-Host "Downloading androidx.annotation 1.3.0..."
        Invoke-WebRequest -Uri "https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.3.0/annotation-1.3.0.jar" -OutFile $annJar -UseBasicParsing
    }
}

$ProjectRoot = (Resolve-Path $ProjectRoot).Path
$SdkRoot = Resolve-SdkRoot -Explicit $SdkRoot
$JavaHome = Resolve-JavaHome -Explicit $JavaHome

if (-not (Test-Path $MtzAssetPath)) {
    throw "Missing MTZ asset: $MtzAssetPath"
}

$cargoToml = Get-Content -Path (Join-Path $ProjectRoot "Cargo.toml") -Raw
if ($cargoToml -match '(?m)^version\s*=\s*"([^"]+)"') {
    $AppVersion = $matches[1]
} else {
    throw "Could not read version from Cargo.toml"
}

$buildTools = Join-Path $SdkRoot "build-tools\36.0.0"
$androidJar = Join-Path $SdkRoot "platforms\android-36\android.jar"
$ndkRoot = Join-Path $SdkRoot "ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64"
$ndkBin = Join-Path $ndkRoot "bin"
$ndkSysrootLib = Join-Path $ndkRoot "sysroot\usr\lib\aarch64-linux-android"

$clangCc = Join-Path $ndkBin "aarch64-linux-android26-clang.cmd"
$clangCxx = Join-Path $ndkBin "aarch64-linux-android26-clang++.cmd"
$llvmAr = Join-Path $ndkBin "llvm-ar.exe"
$llvmReadelf = Join-Path $ndkBin "llvm-readelf.exe"

$aapt2 = Join-Path $buildTools "aapt2.exe"
$d8 = Join-Path $buildTools "d8.bat"
$zipalign = Join-Path $buildTools "zipalign.exe"
$apksigner = Join-Path $buildTools "apksigner.bat"

$javac = Join-Path $JavaHome "bin\javac.exe"
$javaExe = Join-Path $JavaHome "bin\java.exe"
$jarExe = Join-Path $JavaHome "bin\jar.exe"
$keytool = Join-Path $JavaHome "bin\keytool.exe"

foreach ($required in @(
    $androidJar, $clangCc, $clangCxx, $llvmAr, $llvmReadelf,
    $aapt2, $d8, $zipalign, $apksigner, $javac, $javaExe, $jarExe, $keytool
)) {
    if (-not (Test-Path $required)) {
        throw "Missing toolchain component: $required"
    }
}

$androidDir = Join-Path $ProjectRoot "android"
$manifestPath = Join-Path $androidDir "AndroidManifest.xml"
$resDir = Join-Path $androidDir "res"
$javaDir = Join-Path $androidDir "java"
$libsDir = Join-Path $androidDir "libs"

Ensure-AndroidLibs -LibsDir $libsDir

$targetDir = Join-Path $ProjectRoot "target"
$buildDir = Join-Path $targetDir "android-build"
$genDir = Join-Path $buildDir "gen"
$classesDir = Join-Path $buildDir "classes"
$dexDir = Join-Path $buildDir "dex"
$jniOutDir = Join-Path $buildDir "jni\arm64-v8a"

if (Test-Path $buildDir) {
    Remove-Item -Recurse -Force $buildDir
}
New-Item -ItemType Directory -Force -Path $genDir, $classesDir, $dexDir, $jniOutDir, $OutApkDir | Out-Null

$env:JAVA_HOME = $JavaHome
$env:CC_aarch64_linux_android = $clangCc
$env:CXX_aarch64_linux_android = $clangCxx
$env:AR_aarch64_linux_android = $llvmAr
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $clangCc
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = "-C link-arg=-Wl,-z,max-page-size=16384"

Push-Location $ProjectRoot
try {
    Write-Host "[1/9] Running host cargo test..."
    Invoke-Tool -FilePath "cargo" -Arguments @("test")

    Write-Host "[2/9] Running cargo clippy (host + aarch64-linux-android)..."
    Invoke-Tool -FilePath "cargo" -Arguments @("clippy", "--all-targets", "--", "-D", "warnings")
    Invoke-Tool -FilePath "cargo" -Arguments @("clippy", "--target", "aarch64-linux-android", "--lib", "--", "-D", "warnings")

    Write-Host "[3/9] Building release libhyper_vh.so (arm64-v8a)..."
    Invoke-Tool -FilePath "cargo" -Arguments @("build", "--release", "--lib", "--target", "aarch64-linux-android")
}
finally {
    Pop-Location
}

$soPath = Join-Path $targetDir "aarch64-linux-android\release\libhyper_vh.so"
if (-not (Test-Path $soPath)) {
    throw "Missing compiled native library: $soPath"
}

Write-Host "[4/9] Verifying 16KB ELF alignment..."
$elfPhdrs = & $llvmReadelf -l $soPath
if ($LASTEXITCODE -ne 0) { throw "llvm-readelf -l failed" }
$loadCount = 0
foreach ($line in $elfPhdrs) {
    if ($line -match "^\s*LOAD\s+" -and $line -match "(0x[0-9a-fA-F]+)\s*$") {
        $loadCount++
        $alignVal = [Convert]::ToInt64($matches[1], 16)
        if ($alignVal -lt 16384) {
            throw "LOAD segment alignment $alignVal < 16384: $line"
        }
    }
}
if ($loadCount -eq 0) { throw "No LOAD segments found in $soPath" }
Copy-Item -Force $soPath (Join-Path $jniOutDir "libhyper_vh.so")

$elfDynamic = & $llvmReadelf -d $soPath
if ($LASTEXITCODE -ne 0) { throw "llvm-readelf -d failed" }
if ($elfDynamic -match "libc\+\+_shared\.so") {
    Copy-Item -Force (Join-Path $ndkSysrootLib "libc++_shared.so") (Join-Path $jniOutDir "libc++_shared.so")
}

Write-Host "[5/9] Compiling and linking Android resources..."
$resourcesZip = Join-Path $buildDir "resources.zip"
$baseApk = Join-Path $buildDir "base.apk"
Invoke-Tool -FilePath $aapt2 -Arguments @("compile", "--dir", $resDir, "-o", $resourcesZip)
Invoke-Tool -FilePath $aapt2 -Arguments @(
    "link", "--manifest", $manifestPath, "-I", $androidJar, "--java", $genDir, "-o", $baseApk, $resourcesZip
)

Write-Host "[6/9] Compiling Java sources (--release 17 -Xlint:all -Werror)..."
$libJars = @(Get-ChildItem -Path $libsDir -Filter "*.jar" | Sort-Object Name | ForEach-Object { $_.FullName })
$compileCp = (@($androidJar) + $libJars) -join ";"
$javaFiles = @(Get-ChildItem -Path $javaDir, $genDir -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
$javacArgs = @(
    "-encoding", "UTF-8",
    "--release", "17",
    "-classpath", $compileCp,
    "-Xlint:all",
    "-Werror",
    "-d", $classesDir
) + $javaFiles
Invoke-Tool -FilePath $javac -Arguments $javacArgs

$classesJar = Join-Path $buildDir "classes.jar"
Invoke-Tool -FilePath $jarExe -Arguments @("--create", "--file", $classesJar, "-C", $classesDir, ".")

Write-Host "[7/9] Building DEX via d8..."
$dexJars = @($classesJar) + @(
    Get-ChildItem -Path $libsDir -Filter "shizuku-*.jar" | Sort-Object Name | ForEach-Object { $_.FullName }
)
$d8Args = @("--release", "--min-api", "26", "--lib", $androidJar, "--output", $dexDir) + $dexJars
Invoke-Tool -FilePath $d8 -Arguments $d8Args

Write-Host "[8/9] Packaging DEX, native libs, and MTZ asset (STORED)..."
$unsignedApk = Join-Path $buildDir "unsigned.apk"
$packerJava = Join-Path $buildDir "ApkPacker.java"
$packerSource = @'
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class ApkPacker {
    private static void writeStored(ZipOutputStream zos, String entryName, File file) throws Exception {
        byte[] data = Files.readAllBytes(file.toPath());
        CRC32 crc = new CRC32();
        crc.update(data);
        ZipEntry ze = new ZipEntry(entryName);
        ze.setMethod(ZipEntry.STORED);
        ze.setSize(data.length);
        ze.setCompressedSize(data.length);
        ze.setCrc(crc.getValue());
        zos.putNextEntry(ze);
        zos.write(data);
        zos.closeEntry();
    }

    public static void main(String[] args) throws Exception {
        File baseApk = new File(args[0]);
        File dexDir = new File(args[1]);
        File jniDir = new File(args[2]);
        File mtzAsset = new File(args[3]);
        String mtzEntryName = "assets/HyperOS_Stock_Full_VH.mtz";
        File outApk = new File(args[4]);

        File[] dexFiles = dexDir.listFiles((d, name) -> name.endsWith(".dex"));
        File[] soFiles = jniDir.listFiles((d, name) -> name.endsWith(".so"));

        Set<String> overrides = new HashSet<>();
        overrides.add(mtzEntryName);
        if (dexFiles != null) {
            for (File f : dexFiles) overrides.add(f.getName());
        }
        if (soFiles != null) {
            for (File f : soFiles) overrides.add("lib/arm64-v8a/" + f.getName());
        }

        byte[] buf = new byte[65536];
        try (ZipFile zf = new ZipFile(baseApk);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(outApk))) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry src = entries.nextElement();
                if (overrides.contains(src.getName())) continue;
                ZipEntry dst = new ZipEntry(src.getName());
                if (src.getMethod() == ZipEntry.STORED) {
                    dst.setMethod(ZipEntry.STORED);
                    dst.setSize(src.getSize());
                    dst.setCompressedSize(src.getSize());
                    dst.setCrc(src.getCrc());
                } else {
                    dst.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(dst);
                try (InputStream is = zf.getInputStream(src)) {
                    int n;
                    while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }

            if (dexFiles != null) {
                for (File dex : dexFiles) {
                    ZipEntry ze = new ZipEntry(dex.getName());
                    ze.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(ze);
                    try (FileInputStream fis = new FileInputStream(dex)) {
                        int n;
                        while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                    }
                    zos.closeEntry();
                }
            }

            if (soFiles != null) {
                for (File so : soFiles) {
                    writeStored(zos, "lib/arm64-v8a/" + so.getName(), so);
                }
            }

            writeStored(zos, mtzEntryName, mtzAsset);
        }
    }
}
'@
[System.IO.File]::WriteAllText($packerJava, $packerSource, [System.Text.UTF8Encoding]::new($false))
Invoke-Tool -FilePath $javaExe -Arguments @($packerJava, $baseApk, $dexDir, $jniOutDir, $MtzAssetPath, $unsignedApk)

Write-Host "[9/9] Aligning (16KB), signing with persistent release key, and verifying APK..."
$alignedApk = Join-Path $buildDir "aligned.apk"
Invoke-Tool -FilePath $zipalign -Arguments @("-f", "-P", "16", "4", $unsignedApk, $alignedApk)

$ksPass = if ($env:HYPERVH_KS_PASS) { $env:HYPERVH_KS_PASS } else { "hyperosvh2026" }
$keyPass = if ($env:HYPERVH_KEY_PASS) { $env:HYPERVH_KEY_PASS } else { $ksPass }
$keyAlias = "hyperos_vh"

if (-not $KeyStore) {
    $androidUserDir = Join-Path $env:USERPROFILE ".android"
    New-Item -ItemType Directory -Force -Path $androidUserDir | Out-Null
    $KeyStore = Join-Path $androidUserDir "hyperos-viethoa-release.jks"
    if (-not (Test-Path $KeyStore)) {
        Write-Host "Creating persistent release keystore at $KeyStore..."
        Invoke-Tool -FilePath $keytool -Arguments @(
            "-genkeypair",
            "-keystore", $KeyStore,
            "-storepass", $ksPass,
            "-alias", $keyAlias,
            "-keypass", $keyPass,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10000",
            "-dname", "CN=HyperOS VietHoa,O=HyperOSVH,C=VN"
        )
    }
}

$versionedApk = Join-Path $OutApkDir "HyperOS_VietHoa_Mi-v$AppVersion-arm64.apk"
$plainApk = Join-Path $OutApkDir "HyperOS_VietHoa_Mi.apk"

Invoke-Tool -FilePath $apksigner -Arguments @(
    "sign",
    "--ks", $KeyStore,
    "--ks-pass", "pass:$ksPass",
    "--key-pass", "pass:$keyPass",
    "--ks-key-alias", $keyAlias,
    "--out", $versionedApk,
    $alignedApk
)
Invoke-Tool -FilePath $apksigner -Arguments @("verify", "--verbose", $versionedApk)
Invoke-Tool -FilePath $zipalign -Arguments @("-c", "-P", "16", "4", $versionedApk)
Copy-Item -Force $versionedApk $plainApk

$info = Get-Item $versionedApk
$hash = (Get-FileHash -Path $versionedApk -Algorithm SHA256).Hash
Write-Host ""
Write-Host "APK built successfully:"
Write-Host "  Versioned : $($info.FullName)"
Write-Host "  Copy      : $plainApk"
Write-Host "  Size      : $($info.Length) bytes"
Write-Host "  SHA256    : $hash"
