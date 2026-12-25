package com.seibel.distanthorizons.core.util.threading;

import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class PositionalLockProviderTest
{
	@Test
	public void concurrentLookupsAgreeBeforeAnyCallerAcquiresTheLock() throws Exception
	{
		PositionalLockProvider provider = new PositionalLockProvider();
		int workers = 4;
		CyclicBarrier start = new CyclicBarrier(workers);
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		try
		{
			List<Future<ReentrantLock[]>> lookups = new ArrayList<>();
			for (int i = 0; i < workers; i++)
			{
				lookups.add(pool.submit(() ->
				{
					ReentrantLock[] locks = new ReentrantLock[256];
					for (int pos = 0; pos < locks.length; pos++)
					{
						start.await(5, TimeUnit.SECONDS);
						locks[pos] = provider.getLock(1000L + pos);
					}
					return locks;
				}));
			}

			ReentrantLock[] first = lookups.get(0).get(10, TimeUnit.SECONDS);
			for (Future<ReentrantLock[]> lookup : lookups)
			{
				assertArrayEquals(first, lookup.get(5, TimeUnit.SECONDS));
			}
		}
		finally
		{
			pool.shutdownNow();
		}
	}

	@Test
	public void nestedUpdatesCanReenterWithoutBlockingOtherPositions()
	{
		PositionalLockProvider provider = new PositionalLockProvider();
		ReentrantLock outer = provider.getLock(0L);
		outer.lock();
		try
		{
			// Different long values with the same hash must still lock independently.
			assertNotSame(outer, provider.getLock(0x100000001L));
			ReentrantLock inner = provider.getLock(0L);
			assertSame(outer, inner);
			assertTrue(inner.tryLock());
			inner.unlock();
			assertEquals(1, outer.getHoldCount());
		}
		finally
		{
			outer.unlock();
		}
	}

	@Test
	public void unusedLocksCanBeCollectedWhileOtherCallersKeepTheirLocks()
	{
		PositionalLockProvider provider = new PositionalLockProvider();
		ReentrantLock pending = provider.getLock(-1000L);
		WeakReference<ReentrantLock> idle = useAndRelease(provider, 1000L);
		for (int i = 0; i < 10_000; i++)
		{
			ReentrantLock lock = provider.getLock(i % 101);
			lock.lock();
			lock.unlock();
		}

		WeakReference<Object> control = new WeakReference<>(new Object());
		for (int attempt = 0; attempt < 3 && control.get() != null; attempt++)
		{
			System.gc();
		}
		assumeTrue("No collection observed in the test JVM", control.get() == null);
		assertNull(idle.get());
		assertSame(pending, provider.getLock(-1000L));
		assertNotNull(provider.getLock(1000L));
	}

	private static WeakReference<ReentrantLock> useAndRelease(PositionalLockProvider provider, long pos)
	{
		ReentrantLock lock = provider.getLock(pos);
		lock.lock();
		lock.unlock();
		return new WeakReference<>(lock);
	}
}
