param([Parameter(Mandatory)][string]$Destination)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression
$folder = New-Item -ItemType Directory -Force -Path $Destination
$utf = [Text.UTF8Encoding]::new($false)
$epub = Join-Path $folder.FullName 'IH-Alpha.epub'
$fb2 = Join-Path $folder.FullName 'IH-Beta.fb2'
if ((Test-Path $epub) -or (Test-Path $fb2)) {throw 'Use a fresh test directory.'}
function New-TestText([string]$name) {
    (1..80 | ForEach-Object {"<p>$name $_. Ветер с залива качнул фонарь. На берегу загорелись огни, и от пристани отошла лодка. Следующая остановка у старого маяка.</p>"}) -join [Environment]::NewLine
}
function Add-TestEntry([string]$name,[string]$text) {
    $stream=$archive.CreateEntry($name,[IO.Compression.CompressionLevel]::NoCompression).Open()
    try { $bytes=$utf.GetBytes($text); $stream.Write($bytes,0,$bytes.Length) } finally { $stream.Dispose() }
}
$archive=[IO.Compression.ZipFile]::Open($epub,[IO.Compression.ZipArchiveMode]::Create)
try {
    Add-TestEntry 'mimetype' 'application/epub+zip'
    Add-TestEntry 'META-INF/container.xml' '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>'
    Add-TestEntry 'package.opf' '<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">inkhome-alpha-01</dc:identifier><dc:title>IH Alpha</dc:title><dc:language>ru</dc:language><dc:creator>InkHome</dc:creator><meta property="dcterms:modified">2026-12-13T00:00:00Z</meta></metadata><manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/><item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/></spine></package>'
    Add-TestEntry 'nav.xhtml' '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Alpha</title></head><body><nav epub:type="toc"><ol><li><a href="a.xhtml">Alpha</a></li></ol></nav></body></html>'
    Add-TestEntry 'a.xhtml' ('<html xmlns="http://www.w3.org/1999/xhtml"><head><title>IH Alpha</title></head><body><h1>IH Alpha</h1>'+(New-TestText Alpha)+'</body></html>')
} finally { $archive.Dispose() }
[IO.File]::WriteAllText($fb2, ('<?xml version="1.0" encoding="UTF-8"?><FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"><description><title-info><genre>prose</genre><author><nickname>InkHome</nickname></author><book-title>IH Beta</book-title><lang>ru</lang></title-info><document-info><author><nickname>InkHome</nickname></author><date>2026-12-13</date><id>inkhome-beta-01</id><version>1.0</version></document-info></description><body><section><title><p>IH Beta</p></title>'+(New-TestText Beta)+'</section></body></FictionBook>'),$utf)
Get-FileHash $epub,$fb2
