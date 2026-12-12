package mediatoad.media;

import java.util.concurrent.atomic.AtomicBoolean;

public class StartupTracker {

	private final AtomicBoolean ready = new AtomicBoolean(false);

	public void markStartupComplete() {
		this.ready.compareAndSet(false, true);
	}

	public boolean isReady() {
		return this.ready.get();
	}

}
