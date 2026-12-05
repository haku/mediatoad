package mediatoad.db;

import com.google.common.base.Objects;

public class Playback {

	private final long addedMillis;
	private final long lastPlayedMillis;
	private final int startCount;
	private final int completeCount;
	private final boolean excluded;

	public Playback(final long dateAdded, final long dateLastPlayed, final int startCount, final int completeCount, final boolean excluded) {
		this.addedMillis = dateAdded;
		this.lastPlayedMillis = dateLastPlayed;
		this.startCount = startCount;
		this.completeCount = completeCount;
		this.excluded = excluded;
	}

	public long getAddedMillis() {
		return this.addedMillis;
	}

	public long getLastPlayedMillis() {
		return this.lastPlayedMillis;
	}

	public int getStartCount() {
		return this.startCount;
	}

	public int getCompleteCount() {
		return this.completeCount;
	}

	public boolean isExcluded() {
		return this.excluded;
	}

	@Override
	public String toString() {
		return String.format("Playback{%s, %s, %s, %s, %s}", this.addedMillis, this.lastPlayedMillis, this.startCount, this.completeCount, this.excluded);
	}

	@Override
	public boolean equals(final Object aThat) {
		if (aThat == null) return false;
		if (this == aThat) return true;
		if (!(aThat instanceof Playback)) return false;
		final Playback that = (Playback) aThat;

		return Objects.equal(this.addedMillis, that.addedMillis)
				&& Objects.equal(this.lastPlayedMillis, that.lastPlayedMillis)
				&& Objects.equal(this.startCount, that.startCount)
				&& Objects.equal(this.completeCount, that.completeCount)
				&& Objects.equal(this.excluded, that.excluded);
	}

	@Override
	public int hashCode() {
		return Objects.hashCode(this.addedMillis, this.lastPlayedMillis, this.startCount, this.completeCount, this.excluded);
	}

}
