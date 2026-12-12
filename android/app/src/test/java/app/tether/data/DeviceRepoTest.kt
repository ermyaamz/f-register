package app.tether.data

import android.provider.CallLog
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import app.tether.hub.Phone
import app.tether.screens.ScreenRunner
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(ScreenRunner::class)
class DeviceRepoTest {
    private lateinit var sims: SimRepo
    private lateinit var calls: CallLogRepo

    @Before fun setUp() {
        Phone.reset()
        sims = SimRepo(Phone.app)
        calls = CallLogRepo(Phone.app, sims)
    }

    @After fun tearDown() {
        Phone.tearDown()
    }

    @Test fun callLogSinceDeleteAndInsertTest() {
        val c1 = Phone.call("+10000000001", CallLog.Calls.INCOMING_TYPE, date = 100L, dur = 12, account = Phone.SUB_A.toString(), name = "One")
        val c2 = Phone.call("+10000000002", CallLog.Calls.OUTGOING_TYPE, date = 200L, dur = 0)
        val c3 = calls.insertTest("+10000000003")
        assertTrue(c3 > 0)

        val newest = calls.since(0, cap = 2)
        assertEquals(listOf(c2, c3), newest.map { it.id })
        val after = calls.since(c1)
        assertEquals(listOf(c2, c3), after.map { it.id })
        assertEquals(Phone.SUB_A, calls.since(0, cap = 10).first().sub)
        assertEquals(listOf(c1, c2, c3), calls.allIds())

        assertEquals(1, calls.delete(listOf(c2)))
        assertEquals(listOf(c1, c3), calls.allIds())
        assertEquals(2, calls.delete(null))
        assertEquals(emptyList<Long>(), calls.allIds())
    }

    @Test fun simRepoListsSimsResolvesSubMapsNetLabelsAndBuildsStatus() {
        val list = sims.sims()
        assertEquals(2, list.size)
        assertEquals(Phone.SUB_A, list[0].getInt("sub"))
        assertEquals("Line A", list[0].getString("name"))
        assertEquals(Phone.SUB_B, list[1].getInt("sub"))

        assertEquals(Phone.SUB_B, sims.subForAccountId(Phone.SUB_B.toString()))
        assertNull(sims.subForAccountId(null))

        assertEquals(Phone.SUB_B, sims.resolveSub(Phone.SUB_B, forSms = true))
        assertEquals(Phone.SUB_A, sims.resolveSub(9999, forSms = true))

        assertEquals("5G", sims.netLabel(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA))
        assertEquals("LTE+", sims.netLabel(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA))
        assertEquals("LTE", sims.netLabel(TelephonyManager.NETWORK_TYPE_LTE, 0))
        assertEquals("H+", sims.netLabel(TelephonyManager.NETWORK_TYPE_HSPAP, 0))
        assertEquals("3G", sims.netLabel(TelephonyManager.NETWORK_TYPE_UMTS, 0))
        assertEquals("E", sims.netLabel(TelephonyManager.NETWORK_TYPE_EDGE, 0))
        assertEquals("2G", sims.netLabel(TelephonyManager.NETWORK_TYPE_GPRS, 0))
        assertNull(sims.netLabel(TelephonyManager.NETWORK_TYPE_UNKNOWN, 0))

        val st = sims.status(JSONObject().put("running", false))
        assertTrue(st.has("device"))
        assertTrue(st.has("battery"))
        assertEquals(2, st.getJSONArray("sims").length())
        assertFalse(st.getBoolean("wifi"))
    }
}
