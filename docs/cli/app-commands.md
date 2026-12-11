# App Commands

`kompile app` interacts with a running kompile-server instance. These commands let you manage the server from the CLI without using the web UI.

## Ingest

```bash
kompile app ingest file /path/to/document.pdf    # Upload a local file
kompile app ingest path /path/to/documents/       # Register a directory
kompile app ingest url https://docs.example.com   # Add a URL source
kompile app ingest status                         # Check ingestion status
kompile app ingest cancel                         # Cancel running ingestion
kompile app ingest list                           # List ingested documents
```

## Crawl

Start and manage crawl jobs. Running `kompile app crawl` with no subcommand launches the
interactive crawl wizard (sources, indexing, graph extraction, model and presets):

```bash
kompile app crawl                                 # Interactive crawl wizard
kompile app crawl start --source=web --seed=https://example.com
kompile app crawl status                          # Current job status
kompile app crawl pause                           # Pause running job
kompile app crawl resume                          # Resume paused job
kompile app crawl cancel                          # Cancel job
kompile app crawl cleanup                         # Clean up completed jobs
kompile app crawl sources                         # List available source types
```

## Index

Manage the vector index:

```bash
kompile app index status                          # Index status
kompile app index rebuild                         # Rebuild the index
kompile app index vector                          # Vector population status
```

## Jobs

View indexing job history:

```bash
kompile app jobs list                             # List all jobs
kompile app jobs show --id=<jobId>                # Show job details
kompile app jobs logs --id=<jobId>                # View job logs
kompile app jobs stats                            # Job statistics
```

## Setup

Configure a running instance:

```bash
kompile app setup status                          # Readiness check
kompile app setup staging-server                  # Configure staging server
kompile app setup staging                         # Configure model staging
kompile app setup reload                          # Reload configuration
kompile app setup watch                           # Watch setup progress
kompile app setup run                             # Run the full setup wizard
```

## RAG pipeline

Manage RAG pipelines:

```bash
kompile app rag-pipeline list                     # List pipelines
kompile app rag-pipeline templates                # Show available templates
kompile app rag-pipeline show --id=<id>           # Show pipeline details
kompile app rag-pipeline create --template=<t>    # Create from template
kompile app rag-pipeline delete --id=<id>         # Delete a pipeline
kompile app rag-pipeline status --id=<id>         # Pipeline status
kompile app rag-pipeline execute --id=<id>        # Execute a pipeline
kompile app rag-pipeline use --id=<id>            # Set as active pipeline
```

## Subprocess

Monitor subprocesses:

```bash
kompile app subprocess list                       # List running subprocesses
kompile app subprocess status                     # Subprocess status
kompile app subprocess config                     # View subprocess config
kompile app subprocess events                     # Recent subprocess events
kompile app subprocess stats                      # Subprocess statistics
```

## Training

Manage model training. Running `kompile app train` with no subcommand launches the
interactive training wizard:

```bash
kompile app train                                 # Interactive training wizard
kompile app train wizard                          # Same wizard, explicit
kompile app train start --config=train.json       # Start training job
kompile app train list                            # List training jobs
kompile app train status --id=<id>                # Job status
kompile app train logs --id=<id>                  # View training logs
kompile app train cancel --id=<id>                # Cancel a job
kompile app train history                         # Training history
```

## Schedule

Manage scheduled jobs:

```bash
kompile app schedule create --cron="0 0 * * *" --type=crawl
kompile app schedule list
kompile app schedule delete --id=<id>
```

## Ontology

Inspect, certify, exchange, and derive domain ontologies against a running Contextual Intelligence (`:8083`) or Admin (`:8080`) server:

```bash
# List stored ontology schemas
kompile app ontology list

# Readiness & semantic glossary exploration
kompile app ontology readiness --fact-sheet=1
kompile app ontology terms --fact-sheet=1 --query="customer"
kompile app ontology describe Customer --fact-sheet=1
kompile app ontology path Order Region --fact-sheet=1

# Fast answerability pre-flight before running expensive queries
kompile app ontology check-answerable "What was revenue by customer in Pennsylvania?" --fact-sheet=1

# Expert certification (ENTITY_TYPE, FIELD, RELATIONSHIP, or METRIC)
kompile app ontology certify sales-v1 --kind=ENTITY_TYPE --target=Order --by=alice --note="Reviewed with finance"

# Portable export / import (ossie, auto_ontology, owl_turtle, json)
kompile app ontology export sales-v1 --format=ossie --output=sales.ossie.yaml
kompile app ontology import sales.ossie.yaml --target-id=sales-v1 --dry-run
kompile app ontology import sales.ossie.yaml --target-id=sales-v1 --replace

# Auto-derive an ontology draft from a SQL database & validate SQL against it
kompile app ontology derive-sql --jdbc-url="jdbc:postgresql://localhost:5432/sales" --name="Sales SQL" --deny-regex="^tmp_.*"
kompile app ontology validate-sql sales-v1 "SELECT SUM(o.amount) FROM sales.orders o"
```

See **[Ontology Governance, Metrics & Interchange](../concepts/ontology-governance-and-interchange.md)** and **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** for full details on certification, field profiles, conflict detection, and offline `.kgraph` MCP actions.
