import { Request, Response, ServerStatus } from "@cs124/jeed-types"
import React, { PropsWithChildren, useCallback, useContext, useEffect, useState } from "react"

export interface JeedContext {
  available: boolean
  connected: boolean
  status: ServerStatus | undefined
  run: (request: Request, validate?: boolean) => Promise<Response>
}

interface JeedProviderProps {
  server: string
  googleToken?: string | undefined
}

// What a run that the server refused or failed throws. status is the HTTP status. For a 429 (this user is over a
// limit) or a 503 (the server is overloaded or restarting), retryAfterSeconds says when to try again and reason says
// why. Don't retry those automatically: show them to the user. The message is the response text, as before.
export class JeedError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly retryAfterSeconds?: number,
    readonly reason?: string,
  ) {
    super(message)
    this.name = "JeedError"
  }
  // Earlier versions threw the response text itself, so keep string conversion looking the same.
  toString() {
    return this.message
  }
}

const jeedError = async (response: globalThis.Response): Promise<JeedError> => {
  const text = await response.text()
  // The header is only readable cross-origin when the server exposes it, so the body's copy is the fallback.
  let retryAfter = parseInt(response.headers.get("retry-after") || "")
  let reason: string | undefined
  try {
    const body = JSON.parse(text)
    if (isNaN(retryAfter) && typeof body.retryAfterSeconds === "number") {
      retryAfter = body.retryAfterSeconds
    }
    reason = typeof body.reason === "string" ? body.reason : typeof body.error === "string" ? body.error : undefined
  } catch {
    //
  }
  return new JeedError(text, response.status, isNaN(retryAfter) ? undefined : retryAfter, reason)
}

export const JeedProvider: React.FC<PropsWithChildren<JeedProviderProps>> = ({ googleToken, server, children }) => {
  const [status, setStatus] = useState<ServerStatus | undefined>(undefined)

  useEffect(() => {
    fetch(server)
      .then((response) => response.json())
      .then((response) => setStatus(response.status))
      .catch(() => setStatus(undefined))
  }, [server])

  const run = useCallback(
    async (request: Request, validate = false): Promise<Response> => {
      request = validate ? Request.check(request) : request
      const response = await fetch(server, {
        method: "post",
        body: JSON.stringify(request),
        headers: Object.assign(
          { "Content-Type": "application/json" },
          googleToken ? { "google-token": googleToken } : null,
        ),
        credentials: "include",
      })
        .then(async (response) => {
          if (response.status === 200) {
            const r = await response.json()
            setStatus(r.status)
            return r
          } else {
            throw await jeedError(response)
          }
        })
        .catch((err) => {
          // A refusal means the server is there and answering, so it doesn't count as disconnected.
          if (!(err instanceof JeedError && (err.status === 429 || err.status === 503))) {
            setStatus(undefined)
          }
          throw err
        })
      return validate ? Response.check(response) : (response as Response)
    },
    [googleToken, server],
  )

  return (
    <JeedContext.Provider value={{ available: true, status, connected: status !== undefined, run }}>
      {children}
    </JeedContext.Provider>
  )
}

export const useJeed = (): JeedContext => {
  return useContext(JeedContext)
}

export const JeedContext = React.createContext<JeedContext>({
  available: false,
  connected: false,
  status: undefined,
  run: () => {
    throw new Error("Jeed Context not available")
  },
})
