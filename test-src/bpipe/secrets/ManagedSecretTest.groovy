package bpipe.secrets

import static org.junit.Assert.*

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.LongSupplier

import org.junit.Before
import org.junit.Test

import bpipe.PipelineError

/**
 * Tests sharing, renewal, synchronisation and failure handling of leases, using a fake
 * provider and clock.
 */
class ManagedSecretTest {

    static final long HOUR = 3600 * 1000L

    long now = 1_000_000_000L

    /**
     * Fake provider: issues leases for the requested lifetime (capped at maxLifetime),
     * counting calls, optionally slowly or failing.
     */
    class FakeProvider implements SecretProvider {
        AtomicInteger issued = new AtomicInteger()
        List<Long> requested = Collections.synchronizedList([])
        long maxLifetime = Long.MAX_VALUE
        long delayMs = 0
        boolean fail = false
        boolean expires = true

        void configure(String name, Map<String,Object> config) {}

        SecretLease issue(long requestedLifetimeMs) {
            requested << requestedLifetimeMs
            if(delayMs)
                Thread.sleep(delayMs)
            if(fail)
                throw new RuntimeException("no credentials available")
            int n = issued.incrementAndGet()
            return new SecretLease([TOKEN: "token$n".toString()], expires ? now + Math.min(requestedLifetimeMs, maxLifetime) : null)
        }
    }

    FakeProvider provider

    ManagedSecret secret

    @Before
    void setUp() {
        provider = new FakeProvider()
        secret = new ManagedSecret('test', provider, HOUR)
        secret.clock = { now } as LongSupplier
    }

    @Test
    void requestsWalltimePlusBuffer() {
        SecretLease lease = secret.acquire(2 * HOUR)
        assertEquals([3 * HOUR], provider.requested)
        assertEquals(now + 3 * HOUR, lease.expiresAt)
    }

    @Test
    void reusesLeaseWhileItCoversWalltime() {
        SecretLease first = secret.acquire(2 * HOUR)
        now += 30 * 60 * 1000L // 2.5h left: covers 2h + margin
        assertSame(first, secret.acquire(2 * HOUR))
        assertEquals(1, provider.issued.get())

        // A shorter job can still use it later
        now += 60 * 60 * 1000L // 1.5h left
        assertSame(first, secret.acquire(1 * HOUR))
        assertEquals(1, provider.issued.get())
    }

    @Test
    void renewsWhenRemainingLessThanWalltime() {
        SecretLease first = secret.acquire(2 * HOUR)
        now += 61 * 60 * 1000L // 1h59m left: less than 2h
        SecretLease second = secret.acquire(2 * HOUR)
        assertNotSame(first, second)
        assertEquals('token2', second.values.TOKEN)

        // And a longer job than the lease was minted for gets a new one
        SecretLease third = secret.acquire(5 * HOUR)
        assertEquals('token3', third.values.TOKEN)
    }

    @Test
    void renewsWithinSafetyMargin() {
        secret.acquire(2 * HOUR)
        now += HOUR - ManagedSecret.RENEWAL_MARGIN_MS + 1000 // just inside the margin
        secret.acquire(2 * HOUR)
        assertEquals(2, provider.issued.get())
    }

    @Test
    void nonExpiringLeasesAreIssuedEachTime() {
        provider.expires = false
        assertEquals('token1', secret.acquire(HOUR).values.TOKEN)
        assertEquals('token2', secret.acquire(HOUR).values.TOKEN)
    }

    @Test
    void cappedLeaseStillCoveringWalltimeIsAccepted() {
        provider.maxLifetime = (long)(2.5 * HOUR)
        SecretLease lease = secret.acquire(2 * HOUR) // asks for 3h, gets 2.5h
        assertEquals(now + (long)(2.5 * HOUR), lease.expiresAt)
    }

    @Test
    void leaseShorterThanWalltimeIsAnError() {
        provider.maxLifetime = HOUR
        try {
            secret.acquire(2 * HOUR)
            fail('expected error')
        }
        catch(PipelineError e) {
            assertTrue(e.message, e.message.contains('shorter than'))
        }
    }

    @Test
    void failuresAreRememberedBriefly() {
        provider.fail = true
        try { secret.acquire(HOUR); fail() } catch(PipelineError e) { assertTrue(e.message.contains('no credentials')) }

        // Immediately afterwards: fails without calling the provider
        provider.fail = false
        try { secret.acquire(HOUR); fail() } catch(PipelineError e) { assertTrue(e.message.contains('no credentials')) }
        assertEquals(1, provider.requested.size())

        // After the failure memory expires, tries again
        now += ManagedSecret.FAILURE_MEMORY_MS + 1
        assertEquals('token1', secret.acquire(HOUR).values.TOKEN)
    }

    @Test
    void concurrentAcquiresIssueOnce() {
        provider.delayMs = 200
        int threads = 20
        def pool = Executors.newFixedThreadPool(threads)
        CountDownLatch start = new CountDownLatch(1)
        try {
            List<Future<SecretLease>> results = (1..threads).collect {
                pool.submit({ start.await(); secret.acquire(HOUR) } as java.util.concurrent.Callable<SecretLease>)
            }
            start.countDown()
            List<SecretLease> leases = results*.get(10, TimeUnit.SECONDS)
            assertEquals(1, provider.issued.get())
            assertEquals(1, leases.unique(false) { System.identityHashCode(it) }.size())
        }
        finally {
            pool.shutdownNow()
        }
    }

    @Test
    void differentSecretsDoNotBlockEachOther() {
        FakeProvider slow = new FakeProvider(delayMs: 2000)
        ManagedSecret slowSecret = new ManagedSecret('slow', slow, HOUR)
        slowSecret.clock = { now } as LongSupplier
        def pool = Executors.newFixedThreadPool(1)
        try {
            Future f = pool.submit({ slowSecret.acquire(HOUR) } as java.util.concurrent.Callable)
            Thread.sleep(100)
            long t0 = System.currentTimeMillis()
            secret.acquire(HOUR)
            assertTrue(System.currentTimeMillis() - t0 < 1000)
            f.get(10, TimeUnit.SECONDS)
        }
        finally {
            pool.shutdownNow()
        }
    }

    @Test
    void leaseToStringOmitsValues() {
        SecretLease lease = new SecretLease([TOKEN: 'supersecret'], null, 'from somewhere')
        assertFalse(lease.toString().contains('supersecret'))
        assertTrue(lease.toString().contains('TOKEN'))
    }
}
