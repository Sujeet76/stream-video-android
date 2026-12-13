/*
 * Copyright (c) 2014-2026 Stream.io Inc. All rights reserved.
 *
 * Licensed under the Stream License;
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://github.com/GetStream/stream-video-android/blob/main/LICENSE
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.getstream.video.android.core

import io.getstream.video.android.core.base.IntegrationTestBase
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * StreamVideoClient.call() is reached at once from the FCM worker (ring pushes), the socket on IO
 * (ring events, queryCalls) and main (services, receivers, the app). Two Calls for one cid put
 * Telecom on one and the join on the other, so call() must return one instance per cid.
 */
@RunWith(RobolectricTestRunner::class)
class CallRegistryConcurrencyTest : IntegrationTestBase(connectCoordinatorWS = false) {

    private companion object {
        const val THREAD_COUNT = 16
        const val CALLS_PER_THREAD = 50
        const val TIMEOUT_SECONDS = 30L
    }

    @Test
    fun `call from many threads at once returns one instance per cid`() {
        // Goal: no interleaving of call() builds a second Call for a cid. Method: THREAD_COUNT
        // threads released together by a latch each call call() for the same fresh id many
        // times; every returned instance is collected by identity.
        val id = randomUUID()
        val start = CountDownLatch(1)
        val instances = Collections.newSetFromMap(IdentityHashMap<Call, Boolean>())
        val executor = Executors.newFixedThreadPool(THREAD_COUNT)
        try {
            val futures = (0 until THREAD_COUNT).map {
                executor.submit {
                    start.await()
                    repeat(CALLS_PER_THREAD) {
                        val call = client.call("default", id)
                        synchronized(instances) { instances.add(call) }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, instances.size)
        assertSame(instances.single(), client.call("default", id))
    }

    @Test
    fun `cleanup of a stale duplicate keeps the live Call`() {
        // Goal: onCallCleanUp removes only the instance it is given, so a duplicate made before
        // the fix (or any other stale Call) never evicts the live one. Method: clean up a second
        // Call with the cached one's cid, then the cached one itself.
        val id = randomUUID()
        val live = client.call("default", id)
        val stale = Call(client, "default", id, clientImpl.user)

        clientImpl.onCallCleanUp(stale)
        assertSame(live, client.call("default", id))

        clientImpl.onCallCleanUp(live)
        val next = client.call("default", id)
        assertTrue(next !== live, "a cleaned-up Call must not be returned again")
    }
}
