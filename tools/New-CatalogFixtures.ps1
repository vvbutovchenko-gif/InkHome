# Run in PowerShell 7 on Windows. The destination must be a new directory.
param([Parameter(Mandatory)][string]$Destination)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $Destination) { throw 'Choose a new directory' }
$dir = New-Item -ItemType Directory -Path $Destination
$sub = New-Item -ItemType Directory -Path (Join-Path $dir.FullName 'Nested')
Add-Type -AssemblyName System.Drawing
$bmp = [System.Drawing.Bitmap]::new(240,336)
$graphics = [System.Drawing.Graphics]::FromImage($bmp)
$font = [System.Drawing.Font]::new('Arial',52,[System.Drawing.FontStyle]::Bold)
$memory = [System.IO.MemoryStream]::new()
try {
    foreach ($n in 1..25) {
        $number = $n.ToString('00')
        $folder = if ($n -le 15) { $dir } else { $sub }
        $file = if ($n -eq 16) { 'IH-01.fb2' } else { "IH-$number.fb2" }
        $path = Join-Path $folder.FullName $file
        if ($n -eq 25) {
            Set-Content -LiteralPath $path -Value '<broken>' -Encoding utf8
            continue
        }
        $title = if ($n -ge 23) { 'Повтор' } else { "Берег $number" }
        $cover = ''
        $binary = ''
        if ($n % 3 -ne 0) {
            $graphics.Clear([System.Drawing.Color]::White)
            $graphics.FillRectangle([System.Drawing.Brushes]::Black,0,0,240,175)
            $graphics.DrawString("IH",$font,[System.Drawing.Brushes]::White,51,43)
            $graphics.DrawString($number,$font,[System.Drawing.Brushes]::Black,44,201)
            $graphics.DrawRectangle([System.Drawing.Pens]::Black,0,0,239,335)
            $memory.SetLength(0)
            $bmp.Save($memory,[System.Drawing.Imaging.ImageFormat]::Png)
            $data = [Convert]::ToBase64String($memory.ToArray())
            $cover = '<coverpage><image l:href="#cover"/></coverpage>'
            $binary = "<binary id='cover' content-type='image/png'>$data</binary>"
        }
        @"
<?xml version="1.0" encoding="utf-8"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
<description><title-info><genre>other</genre><author><nickname>Автор $($n % 4)</nickname></author>
<book-title>$title</book-title>$cover<lang>ru</lang></title-info></description>
<body><section><p>Тестовая книга InkHome $number</p></section></body>$binary</FictionBook>
"@ | Set-Content -LiteralPath $path -Encoding utf8
    }
} finally {
    $memory.Dispose()
    $font.Dispose()
    $graphics.Dispose()
    $bmp.Dispose()
}
Get-ChildItem -LiteralPath $dir.FullName -Recurse -File | Measure-Object | Select-Object Count
