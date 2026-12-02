#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:9090/api/ragent',
    [string]$Username = 'admin',
    [string]$Password = $env:RAGENT_ADMIN_PASSWORD,
    [string]$EmbeddingModel = 'qwen-emb-8b',
    [int]$ExpectedDimension = 1536,
    [string]$PostgresContainer = 'ragent-postgres',
    [string]$ReportDirectory,
    [int]$ProcessingTimeoutSeconds = 900,
    [switch]$PlanOnly
)

$ErrorActionPreference = 'Stop'
$workspace = Split-Path -Parent $PSScriptRoot
$sourceRoot = Join-Path $workspace 'resources/docs/knowledge'
if (-not $ReportDirectory) {
    $ReportDirectory = Join-Path $workspace ('artifacts/enterprise-kb-import-' + (Get-Date -Format 'yyyyMMdd'))
}
$null = New-Item -ItemType Directory -Path $ReportDirectory -Force
$BaseUrl = $BaseUrl.TrimEnd('/')
$chunkConfig = @{ targetChars = 1400; maxChars = 1800; minChars = 600; overlapChars = 0 }
$groups = @(
    @{ name = '企业示例-人事制度'; collection = 'enterprise-eval-hr'; directory = 'group/hr' },
    @{ name = '企业示例-IT支持'; collection = 'enterprise-eval-it'; directory = 'group/it' },
    @{ name = '企业示例-财务开票'; collection = 'enterprise-eval-finance'; directory = 'group/group-finance' },
    @{ name = '企业示例-OA数据安全'; collection = 'enterprise-eval-oa-security'; directory = 'biz/biz-oa' },
    @{ name = '企业示例-保险数据安全'; collection = 'enterprise-eval-ins-security'; directory = 'biz/biz-ins' }
)
$sources = @(
    foreach ($group in $groups) {
        foreach ($file in (Get-ChildItem -LiteralPath (Join-Path $sourceRoot $group.directory) -File -Filter '*.md' | Sort-Object Name)) {
            [pscustomobject]@{
                group = $group.name; collection = $group.collection; name = $file.Name
                path = $file.FullName; bytes = $file.Length
                sha256 = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
            }
        }
    }
)
if ($sources.Count -ne 9) { throw "Expected exactly 9 source documents; found $($sources.Count). Review the plan before importing." }
$plan = [ordered]@{
    status = 'input_plan'; createdAt = (Get-Date).ToString('o')
    embeddingModel = $EmbeddingModel; chunkStrategy = 'structure_aware'; chunkConfig = $chunkConfig
    groups = $groups; documents = $sources
}
$utf8 = [System.Text.UTF8Encoding]::new($false)
[System.IO.File]::WriteAllText((Join-Path $ReportDirectory 'plan.json'), ($plan | ConvertTo-Json -Depth 10), $utf8)
if ($PlanOnly) {
    Write-Output "Plan only: 5 knowledge bases / 9 documents. No API or database writes. $ReportDirectory"
    return
}
if ([string]::IsNullOrWhiteSpace($Password)) { throw 'Set RAGENT_ADMIN_PASSWORD or pass -Password. Credentials are never written to reports.' }
$script:authHeaders = @{}
function Invoke-RagentApi {
    param([string]$Path, [string]$Method = 'Get', [object]$Body, [hashtable]$Form)
    $parameters = @{ Uri = "$BaseUrl$Path"; Method = $Method; Headers = $script:authHeaders; TimeoutSec = 120 }
    if ($Form) { $parameters.Form = $Form }
    elseif ($null -ne $Body) {
        $parameters.ContentType = 'application/json; charset=utf-8'
        $parameters.Body = [System.Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 10))
    }
    $response = Invoke-RestMethod @parameters
    if ([string]$response.code -ne '0') { throw "API $Path failed: $($response.message)" }
    return $response.data
}
function Get-RagentPages {
    param([string]$Path)
    $items = [System.Collections.Generic.List[object]]::new()
    $pageNumber = 1
    do {
        $page = Invoke-RagentApi -Path "${Path}?current=$pageNumber&size=100"
        foreach ($item in @($page.records)) { if ($null -ne $item) { $items.Add($item) } }
        $pageNumber++
    } while ($items.Count -lt [long]$page.total -and @($page.records).Count -gt 0)
    return $items.ToArray()
}
function Read-PgLines {
    param([string]$Sql)
    $lines = @($Sql | & docker exec -i $PostgresContainer psql -v ON_ERROR_STOP=1 -U postgres -d ragent -A -t)
    if ($LASTEXITCODE -ne 0) { throw 'Read-only PostgreSQL verification failed.' }
    return @($lines | ForEach-Object { $_.Trim() } | Where-Object { $_ })
}
$login = Invoke-RagentApi -Path '/auth/login' -Method Post -Body @{ username = $Username; password = $Password }
if (-not $login.token) { throw 'Login returned no authentication token.' }
$script:authHeaders = @{ Authorization = $login.token }
$httpClient = [System.Net.Http.HttpClient]::new()
$httpClient.DefaultRequestHeaders.Add('Authorization', [string]$login.token)
$httpClient.Timeout = [TimeSpan]::FromSeconds(120)
$completed = [System.Collections.Generic.List[object]]::new()
$allChunks = [System.Collections.Generic.List[object]]::new()
try {
    $existingBases = @(Get-RagentPages '/knowledge-base')
    # Read-only preflight BEFORE any knowledge-base creation.
    $null = Read-PgLines 'SELECT 1 FROM t_knowledge_vector LIMIT 1;'
    foreach ($group in $groups) {
        $matches = @($existingBases | Where-Object { $_.collectionName -eq $group.collection })
        if ($matches.Count -gt 1) { throw "Ambiguous collection: $($group.collection)" }
        if ($matches.Count -eq 1) {
            $kb = $matches[0]
            if ($kb.name -ne $group.name -or $kb.embeddingModel -ne $EmbeddingModel) {
                throw "Existing collection $($group.collection) has a different name or embedding model; refusing to overwrite."
            }
            $kbId = [string]$kb.id
        } else {
            if (@($existingBases | Where-Object { $_.name -eq $group.name }).Count -gt 0) { throw "Name collision: $($group.name)" }
            $kbId = [string](Invoke-RagentApi -Path '/knowledge-base' -Method Post -Body @{
                name = $group.name; collectionName = $group.collection; embeddingModel = $EmbeddingModel
            })
        }
        Write-Output "Knowledge base: $($group.name) / $kbId / $($group.collection)"
        $existingDocs = @(Get-RagentPages "/knowledge-base/$kbId/docs")
        foreach ($source in @($sources | Where-Object { $_.collection -eq $group.collection })) {
            $sameName = @($existingDocs | Where-Object { $_.docName -eq $source.name })
            if ($sameName.Count -gt 1) { throw "Duplicate document names in target knowledge base: $($source.name)" }
            if ($sameName.Count -eq 1) {
                $document = $sameName[0]
                $bytes = $httpClient.GetByteArrayAsync("$BaseUrl/knowledge-base/docs/$($document.id)/file").GetAwaiter().GetResult()
                $storedHash = [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
                if ($storedHash -ne $source.sha256) { throw "Stored source differs from local file: $($source.name). No overwrite performed." }
            } else {
                $document = Invoke-RagentApi -Path "/knowledge-base/$kbId/docs/upload" -Method Post -Form @{
                    file = Get-Item -LiteralPath $source.path; sourceType = 'file'; processMode = 'chunk'
                    chunkStrategy = 'structure_aware'; chunkConfig = ($chunkConfig | ConvertTo-Json -Compress)
                }
            }
            $docId = [string]$document.id
            if ($docId -notmatch '^\d{1,20}$') { throw 'Unexpected document ID; refusing database verification.' }
            if ($document.status -eq 'failed') { throw "Previously failed document requires inspection: $($source.name) / $docId" }
            if ($document.status -notin @('success', 'running')) {
                $null = Invoke-RagentApi -Path "/knowledge-base/docs/$docId/chunk" -Method Post
            }
            $deadline = [DateTime]::UtcNow.AddSeconds($ProcessingTimeoutSeconds)
            do {
                $document = Invoke-RagentApi -Path "/knowledge-base/docs/$docId"
                if ($document.status -eq 'failed') { throw "Processing failed: $($source.name) / $docId. Inspect its chunk logs before retrying." }
                if ($document.status -eq 'success') { break }
                if ([DateTime]::UtcNow -ge $deadline) { throw "Processing timeout: $($source.name) / $docId" }
                Start-Sleep -Seconds 2
            } while ($true)
            $chunks = @(Get-RagentPages "/knowledge-base/docs/$docId/chunks")
            if ($chunks.Count -eq 0 -or $chunks.Count -ne [int]$document.chunkCount) { throw "Chunk count mismatch: $($source.name)" }
            $vectorIds = @(Read-PgLines "SELECT id FROM t_knowledge_vector WHERE collection_name='$($group.collection)' AND metadata->>'doc_id'='$docId' ORDER BY id;")
            $difference = @(Compare-Object -ReferenceObject @($chunks | ForEach-Object { [string]$_.id }) -DifferenceObject $vectorIds)
            if ($difference.Count -gt 0 -or $vectorIds.Count -ne $chunks.Count) { throw "Chunk/vector ID mismatch: $($source.name)" }
            $dimensions = @(Read-PgLines "SELECT DISTINCT vector_dims(embedding) FROM t_knowledge_vector WHERE collection_name='$($group.collection)' AND metadata->>'doc_id'='$docId';")
            if ($dimensions.Count -ne 1 -or [int]$dimensions[0] -ne $ExpectedDimension) { throw "Unexpected vector dimensions: $($source.name)" }
            $completed.Add([pscustomobject]@{
                kbName = $group.name; kbId = $kbId; collection = $group.collection; docId = $docId
                docName = $source.name; sourcePath = $source.path; sha256 = $source.sha256
                embeddingModel = $EmbeddingModel; status = $document.status
                chunkCount = $chunks.Count; vectorCount = $vectorIds.Count; dimension = [int]$dimensions[0]
            })
            foreach ($chunk in $chunks) {
                $allChunks.Add([pscustomobject]@{ collection = $group.collection; docName = $source.name; docId = $docId; chunk = $chunk })
            }
            [System.IO.File]::WriteAllText((Join-Path $ReportDirectory 'imported-documents.json'), (ConvertTo-Json -InputObject $completed.ToArray() -Depth 12), $utf8)
            [System.IO.File]::WriteAllLines((Join-Path $ReportDirectory 'chunks.jsonl'), [string[]]@($allChunks | ForEach-Object { $_ | ConvertTo-Json -Depth 10 -Compress }), $utf8)
            Write-Output "Verified: $($source.name) / $($chunks.Count) chunks and vectors / $($dimensions[0]) dimensions"
        }
    }
    if ($completed.Count -ne 9) { throw "Expected 9 verified documents; found $($completed.Count)." }
    $verification = [ordered]@{
        status = 'complete'; verifiedAt = (Get-Date).ToString('o'); baseUrl = $BaseUrl
        knowledgeBases = 5; documents = $completed.Count
        chunks = [int](($completed | Measure-Object -Property chunkCount -Sum).Sum)
        vectors = [int](($completed | Measure-Object -Property vectorCount -Sum).Sum)
        dimension = $ExpectedDimension; embeddingModel = $EmbeddingModel
        checks = @('document processing success', 'source hash checked on reuse', 'nonempty chunks', 'chunk/vector ID equality', 'vector dimensions')
        documentsFile = 'imported-documents.json'; evidenceFile = 'chunks.jsonl'
    }
    [System.IO.File]::WriteAllText((Join-Path $ReportDirectory 'verification.json'), ($verification | ConvertTo-Json -Depth 10), $utf8)
    Write-Output "COMPLETE: $($completed.Count) documents imported and verified. Reports: $ReportDirectory"
} finally {
    $httpClient.Dispose()
    $script:authHeaders = @{}
}
