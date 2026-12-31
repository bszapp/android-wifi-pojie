package android.net;

import android.content.Context;
import android.os.Looper;

/** System API signature only. The service uses the framework implementation. */
public abstract class NetworkAgent {
    public NetworkAgent(Context context, Looper looper, String tag, NetworkCapabilities capabilities,
                        LinkProperties properties, int score, NetworkAgentConfig config, NetworkProvider provider) {}
    public Network register() { throw new UnsupportedOperationException(); }
    public void markConnected() {}
    public void sendLinkProperties(LinkProperties properties) {}
    public void unregister() {}
}
