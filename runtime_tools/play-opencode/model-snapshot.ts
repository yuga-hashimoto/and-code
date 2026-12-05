import { filterProvidersByModelType, generateCatalog, parseModelTypes } from "./packages/core/src/index"
import { canonicalJson } from "./andcode-canonical-json"
const { providers } = await generateCatalog(import.meta.dir)
const catalog = filterProvidersByModelType(providers, parseModelTypes(""))
if (!catalog.openai || !catalog.anthropic || !catalog.opencode) {
  throw new Error("Unexpectedly incomplete offline model catalog")
}
await Bun.write(process.argv[2], canonicalJson(catalog))
