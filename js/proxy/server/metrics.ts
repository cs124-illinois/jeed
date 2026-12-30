// Counters for GET /metrics, in the Prometheus text format, like the backend's. Labels are short fixed lists (signed
// in or not, an outcome, a reason), never an email or an address, so the number of series stays bounded and nothing
// here identifies anyone.

export type Labels = Record<string, string>

const escape = (value: string) => value.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, " ")

const render = (labels: Labels) => {
  const names = Object.keys(labels).sort()
  return names.length === 0 ? "" : `{${names.map((name) => `${name}="${escape(labels[name])}"`).join(",")}}`
}

export class Metrics {
  private readonly counters = new Map<string, { help: string; values: Map<string, number> }>()

  // Adds one to a counter.
  count(name: string, help: string, labels: Labels = {}) {
    let counter = this.counters.get(name)
    if (counter === undefined) {
      counter = { help, values: new Map() }
      this.counters.set(name, counter)
    }
    const key = render(labels)
    counter.values.set(key, (counter.values.get(key) ?? 0) + 1)
  }

  // The counters, then gauges read at the moment of the scrape.
  render(gauges: { name: string; help: string; value: number }[] = []): string {
    const lines: string[] = []
    for (const name of [...this.counters.keys()].sort()) {
      const { help, values } = this.counters.get(name)!
      lines.push(`# HELP ${name} ${help}`, `# TYPE ${name} counter`)
      for (const key of [...values.keys()].sort()) {
        lines.push(`${name}${key} ${values.get(key)}`)
      }
    }
    for (const { name, help, value } of gauges) {
      lines.push(`# HELP ${name} ${help}`, `# TYPE ${name} gauge`, `${name} ${value}`)
    }
    return lines.join("\n") + "\n"
  }
}
