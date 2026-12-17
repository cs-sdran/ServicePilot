# Use an allowlisted context when Docker Desktop cannot traverse local test caches.
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '../..')
try {
    $name = 'build-' + [guid]::NewGuid().ToString('N')
    $context = "infra/.demo/$name"
    $sources = @(
        'java-service/pom.xml', 'java-service/src/main',
        'python-agent/requirements.txt', 'python-agent/app', 'python-agent/knowledge',
        'workbench/package.json', 'workbench/package-lock.json', 'workbench/index.html',
        'workbench/vite.config.js', 'workbench/tsconfig.json', 'workbench/server.mjs',
        'workbench/src', 'infra/demo/identity.mjs', 'infra/Dockerfile.java',
        'infra/Dockerfile.python', 'infra/Dockerfile.workbench', '.dockerignore'
    )
    foreach ($source in $sources) {
        $destination = "$context/$source"
        New-Item -ItemType Directory -Force -Path (Split-Path $destination) | Out-Null
        Copy-Item -LiteralPath $source -Destination $destination -Recurse -Exclude __pycache__
    }
    $override = "$context/override.yaml"
    'services:' | Set-Content $override -Encoding ascii
    foreach ($service in 'java','workbench','python-api','python-worker') {
        "  ${service}: {build: {context: ./.demo/$name}}" | Add-Content $override -Encoding ascii
    }
    docker compose --env-file infra/.env -f infra/compose.yaml -f $override up -d --build
    if ($LASTEXITCODE -ne 0) { throw 'ServicePilot compose up failed' }
} finally {
    Pop-Location
}
