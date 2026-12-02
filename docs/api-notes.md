# Dictation API notes

The signed-in desktop and Android clients request a Live session from the AiMagic gateway and connect to the WebSocket path returned with the single-use ticket. Both send mono 16 kHz PCM and signal the end of the audio. The client assembles final transcript frames and can send the text back to the gateway for cleanup.

The backend selects the provider models for dictation, cleanup, Ask and commands. Clients use operation aliases advertised by the gateway. Settings offers a connection test for the signed-in installation.

See the [endpoint inventory](backend-integration-audit.md) for sign-in, Live, generate, usage and session lifecycle calls.
