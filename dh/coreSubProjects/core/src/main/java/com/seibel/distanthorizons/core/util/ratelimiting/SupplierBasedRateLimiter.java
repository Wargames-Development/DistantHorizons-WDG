package com.seibel.distanthorizons.core.util.ratelimiting;

import com.google.common.annotations.Beta;
import com.google.common.util.concurrent.RateLimiter;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Limits rate of tasks based on a given limit supplier. <br>
 * If the rate limit is exceeded, acquisitions will fail and the provided failure handler will be called instead.
 * @param <TFailObject> Type of the object sent to the failure handler.
 *
 * @apiNote <b>UnstableApiUsage</b> warning suppression is due to Google having marked {@link RateLimiter} as {@link Beta}
 *          for the past 5 years. Considering how long it's been "unstable" we probably don't have anything to worry about. <br>
 *          <a href="https://github.com/google/guava/issues/2797"> https://github.com/google/guava/issues/2797 </a>
 */
@SuppressWarnings("UnstableApiUsage")
public class SupplierBasedRateLimiter<TFailObject>
{
	private final Supplier<Integer> maxRateSupplier;
	private final Consumer<TFailObject> onFailureConsumer;
	
	private RateLimiter rateLimiter;
	private long resumeAtNanos = System.nanoTime();
	
	
	
	//=============//
	// constructor //
	//=============//
	
	public SupplierBasedRateLimiter(Supplier<Integer> maxRateSupplier) { this(maxRateSupplier, ignored -> { }); }
	public SupplierBasedRateLimiter(Supplier<Integer> maxRateSupplier, Consumer<TFailObject> onFailureConsumer)
	{
		this.maxRateSupplier = maxRateSupplier;
		this.onFailureConsumer = onFailureConsumer;
	}
	
	
	
	//==================//
	// lock acquisition //
	//==================//
	
	@SuppressWarnings("BooleanMethodIsAlwaysInverted")
	public boolean tryAcquire(TFailObject failContext) { return this.tryAcquire(failContext, 1); }
	public boolean tryAcquire() { return this.tryAcquire(null, 1); }
	public boolean tryAcquire(TFailObject failContext, int permits)
	{
		synchronized (this)
		{
			RateLimiter limiter = this.currentLimiter();
			if (limiter != null && limiter.tryAcquire(permits)) return true;
		}
		this.onFailureConsumer.accept(failContext);
		return false;
	}
	
	/** Back off for one second without occupying a network worker or banking a retry burst. */
	public synchronized void acquireAll()
	{
		this.rateLimiter = null;
		this.resumeAtNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
	}

	// Called under this limiter's lock. The queue's session is unavailable during construction.
	// Guava 17 rescales an infinite initial bucket to NaN, making every tryAcquire succeed.
	private RateLimiter currentLimiter()
	{
		if (this.rateLimiter == null)
		{
			if (System.nanoTime() - this.resumeAtNanos < 0) return null;
			this.rateLimiter = RateLimiter.create(this.maxRateSupplier.get());
		}
		else
		{
			this.rateLimiter.setRate(this.maxRateSupplier.get());
		}
		return this.rateLimiter;
	}

	/** @return the number of locks acquired */
	public synchronized int acquireOrDrain(int requestedPermits)
	{
		RateLimiter limiter = this.currentLimiter();
		if (limiter == null) return 0;

		// Guava's bursty limiter stores up to one second of permits plus one fresh acquisition.
		long limit = Math.min(requestedPermits, Math.round(limiter.getRate()) + 1);
		int acquiredCount = 0;
		while (acquiredCount < limit && limiter.tryAcquire())
		{
			acquiredCount++;
		}
		return acquiredCount;
	}
	
}
