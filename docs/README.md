# Kompile Documentation

The published documentation site lives at **[docs.getkompile.com](https://docs.getkompile.com/)** (built with VitePress from this `docs/` directory).

## Documentation flow (section entrypoints)

Every section begins with an entrypoint page that lays out the reading order for that area:

| Step | Section | Local file | Live URL |
|---|---|---|---|
| **1** | **Start Here (Quick Start & Playbooks)** | [getting-started/README.md](getting-started/README.md) · [getting-started/software-factories.md](getting-started/software-factories.md) · [getting-started/data-wrangling-and-logistics.md](getting-started/data-wrangling-and-logistics.md) · [getting-started/companion-modules.md](getting-started/companion-modules.md) | [/getting-started/](https://docs.getkompile.com/getting-started/) · [/getting-started/software-factories](https://docs.getkompile.com/getting-started/software-factories) · [/getting-started/data-wrangling-and-logistics](https://docs.getkompile.com/getting-started/data-wrangling-and-logistics) |
| **2** | **Quickstarts by Audience** | [getting-started/quickstarts.md](getting-started/quickstarts.md) | [/getting-started/quickstarts](https://docs.getkompile.com/getting-started/quickstarts) |
| **3** | **Hands-On Walkthroughs** | [getting-started/walkthroughs.md](getting-started/walkthroughs.md) | [/getting-started/walkthroughs](https://docs.getkompile.com/getting-started/walkthroughs) |
| **4** | **Harness Deep Dive** | [concepts/harness.md](concepts/harness.md) | [/concepts/harness](https://docs.getkompile.com/concepts/harness) |
| **5** | **Coding Tools** | [coding/README.md](coding/README.md) | [/coding/](https://docs.getkompile.com/coding/) |
| **6** | **CLI, Slash Commands & Workflows** | [cli/README.md](cli/README.md) | [/cli/](https://docs.getkompile.com/cli/) |
| **7** | **MCP Tools & Configuration** | [mcp/README.md](mcp/README.md) · [configuration/README.md](configuration/README.md) | [/mcp/](https://docs.getkompile.com/mcp/) · [/configuration/](https://docs.getkompile.com/configuration/) |
| **8** | **Local Models, Server & Staging** | [local-models/README.md](local-models/README.md) · [model-staging/README.md](model-staging/README.md) · [server/README.md](server/README.md) | [/local-models/](https://docs.getkompile.com/local-models/) |
| **9** | **Platform Concepts** | [concepts/README.md](concepts/README.md) | [/concepts/](https://docs.getkompile.com/concepts/) |
| **10** | **Architecture & Development** | [architecture/README.md](architecture/README.md) · [development/README.md](development/README.md) | [/architecture/](https://docs.getkompile.com/architecture/) |

## Building the docs locally

```bash
npm --prefix docs ci
npm --prefix docs run dev      # Local preview server
npm --prefix docs run build    # Production static build
```
