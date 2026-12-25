package com.seibel.distanthorizons.core.util.threading;

import com.google.common.collect.MapMaker;

import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/** One reentrant lock per section position while any caller still references it. */
public class PositionalLockProvider
{
	// Weak values let unused locks go without a cleanup task or an expiry scan.
	// Keys must use value equality: the same position can be boxed into different Longs.
	private final ConcurrentMap<Long, ReentrantLock> lockByPos = new MapMaker().weakValues().makeMap();

	/** Keep the returned lock in a local variable through the matching unlock. */
	public ReentrantLock getLock(long pos)
	{
		Long key = pos;
		ReentrantLock lock = this.lockByPos.get(key);
		if (lock != null)
		{
			return lock;
		}

		// Publish atomically, keeping a strong reference even between lookup and lock().
		ReentrantLock candidate = new ReentrantLock();
		ReentrantLock existing = this.lockByPos.putIfAbsent(key, candidate);
		return existing != null ? existing : candidate;
	}
}
