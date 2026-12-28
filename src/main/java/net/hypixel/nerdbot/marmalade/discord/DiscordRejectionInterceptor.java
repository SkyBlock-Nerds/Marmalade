package net.hypixel.nerdbot.marmalade.discord;

import net.hypixel.nerdbot.marmalade.resilience.DiscordRejectionCounter;
import okhttp3.Interceptor;
import okhttp3.Response;

import java.io.IOException;
import java.util.Objects;

/** Feeds Discord HTTP rejection responses into a process-wide bulk-request safety stop. */
public final class DiscordRejectionInterceptor implements Interceptor {

    private final DiscordRejectionCounter counter;

    public DiscordRejectionInterceptor(DiscordRejectionCounter counter) {
        this.counter = Objects.requireNonNull(counter, "counter");
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        counter.recordResponse(response.code());
        return response;
    }
}
