# WiFi 工具箱

**上个稳定版本请访问[v3.x仓库](https://github.com/bszapp/android-wifi-pojie/tree/v3.x)**

v3.1施工中……请在[telegram频道](https://t.me/bszapp)中查看最新进展及讨论交流，也可以在pre-release中下载自动构建版本使用（有啥功能自己看着办）。

## 一键打包

```powershell
[Console]::OutputEncoding=[System.Text.UTF8Encoding]::new(); $OutputEncoding=[System.Text.UTF8Encoding]::new(); Add-Type -AssemblyName System.IO.Compression.FileSystem; $zipName="$(Get-Date -Format 'yyyyMMddHHmmss').zip"; $zip=(Join-Path $PWD $zipName); Remove-Item $zip -ErrorAction SilentlyContinue; $archive=[System.IO.Compression.ZipFile]::Open($zip,'Create'); try { git -c core.quotepath=false ls-files --cached --others --exclude-standard | ? { $_ -and ($_ -notmatch '^[^\\/]+\.zip$') -and (Test-Path -LiteralPath $_ -PathType Leaf) } | % { [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,(Resolve-Path -LiteralPath $_).Path,($_ -replace '\\','/')) > $null } } finally { $archive.Dispose() }
```
