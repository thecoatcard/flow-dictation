export interface CleanupClient {
  /** Returns the model's text for one cleanup request. Rejects on failure or abort. */
  generate(
    system: string,
    user: string,
    signal?: AbortSignal,
    /** `search`: let the model look things up on the web (web search through the gateway), for questions about current facts. */
    options?: { search?: boolean },
  ): Promise<string>;
}
