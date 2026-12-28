package com.ipvio.stream

import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LiveBundleLogicTest {
    @Test fun guideCanLookUpPreparedBundlesWithoutBuildingAnUnselectedList() {
        val channels = List(360) { n ->
            channel("cache-$n", "Fixture Channel ${n / 2} " + if (n % 2 == 0) "HD" else "FHD", "Fixture")
        }
        assertNull(LiveBundleLogic.cachedBundle(channels))
        val prepared = LiveBundleLogic.bundle(channels)
        assertSame(prepared, LiveBundleLogic.cachedBundle(channels))
        assertNull(LiveBundleLogic.cachedBundle(ArrayList(channels)))
        assertEquals(180, prepared.list.size)
        assertEquals(channels[1].id, prepared.list.first().id)
    }

    @Test fun cancelledCategoryGroupingLeavesNoPartialBundleForTheNextVisit() {
        val channels = List(600) { channel("stream-$it", "Channel $it", "Fixture") }
        var checks = 0
        try {
            LiveBundleLogic.bundle(channels) { if (++checks == 2) throw CancellationException() }
            fail("Grouping continued after cancellation")
        } catch (_: CancellationException) {
            assertNull(LiveBundleLogic.cachedBundle(channels))
        }
        assertEquals(channels, LiveBundleLogic.bundle(channels).list)
    }

    @Test fun rawGoesLastEvenWhenItAlsoAdvertisesUhd() {
        val rawUhd = channel("raw-uhd", "PL RAW | Zoom TV ᵁᴴᴰ", "PL| OGÓLNE HD/RAW")
        val rawGroup = channel("raw-group", "Zoom TV", "PL| OGÓLNE ᴿᴬᵂ").copy(quality = "4K")
        val hd = channel("hd", "PL| Zoom TV ᴴᴰ", "PL| OGÓLNE HD/RAW").copy(quality = "4K")
        val fhd = channel("fhd", "Zoom TV FHD", "PL| OGÓLNE")
        val uhd = channel("uhd", "PL: Zoom TV 4K", "PL| OGÓLNE")
        val channels = listOf(rawUhd, rawGroup, hd, fhd, uhd)
        val expected = listOf(uhd, fhd, hd, rawUhd, rawGroup)

        val bundle = LiveBundleLogic.bundle(channels)
        assertEquals(listOf(uhd), bundle.list)
        assertEquals(expected, bundle.variants.getValue("uhd"))
        assertEquals(expected, LiveBundleLogic.variantsOf(hd, channels))
        assertEquals(listOf("UHD", "FHD", "HD", "UHD · RAW", "RAW"), expected.map(LiveBundleLogic::variantLabel))
        assertEquals(7, LiveBundleLogic.rank("Film UHD RAW", null))
    }

    @Test fun qualityGroupsAndStreamsKeepTheBestVariantFirst() {
        val raw = channel("raw", "TVN24 RAW", "Informacyjne HD/RAW").copy(quality = "HD")
        val hd = channel("hd", "TVN24 HD", "Informacyjne HD/RAW").copy(quality = "4K")
        val uhd = channel("uhd", "TVN24 UHD", "Informacyjne UHD")
        val other = channel("bis", "TVN24 BIS HD", "Informacyjne UHD")
        val groups = CatBundleLogic.merge(listOf(raw, hd, uhd, other).groupBy { it.group })
        assertEquals(listOf("Informacyjne"), groups.keys.toList())

        val bundled = LiveBundleLogic.bundle(groups.getValue("Informacyjne"))
        assertEquals(listOf(uhd, other), bundled.list)
        assertEquals(listOf("UHD", "HD", "RAW"), bundled.variants.getValue(uhd.id).map(LiveBundleLogic::variantLabel))
        assertEquals("TVN24", LiveBundleLogic.displayName("TVN24 [UHD]"))
        assertEquals(listOf(raw, other), LiveBundleLogic.withVariant(bundled.list, uhd, raw))
    }

    @Test fun providerSuperscriptsAndChannelNumberSpacingDoNotSplitQualityVariants() {
        val raw = channel("raw", "PL: TVN24 ᴿᴬᵂ", "PL| INFORMACYJNE ᴴᴰ/ᴿᴬᵂ").copy(lang = "pl")
        val hd = channel("hd", "PL: TVN24ᴴᴰ", "PL| INFORMACYJNE ᴴᴰ/ᴿᴬᵂ").copy(lang = "pl")
        val uhd = channel("uhd", "TVN 24 ᵁᴴᴰ", "PL| INFORMACYJNE ᵁᴴᴰ")
        val bis = channel("bis", "TVN24 BIS ᴴᴰ", "PL| INFORMACYJNE ᴴᴰ/ᴿᴬᵂ").copy(lang = "pl")
        val groups = CatBundleLogic.merge(listOf(raw, hd, uhd, bis).groupBy { it.group })
        assertEquals(listOf("PL| INFORMACYJNE"), groups.keys.toList())
        val bundled = LiveBundleLogic.bundle(groups.values.single())
        assertEquals(listOf(uhd, bis), bundled.list)
        assertEquals(listOf("UHD", "HD", "RAW"), bundled.variants.getValue(uhd.id).map(LiveBundleLogic::variantLabel))
        assertEquals("TVN24", LiveBundleLogic.displayName("TVN24ᴴᴰ"))
        assertEquals("TVN24 BIS", LiveBundleLogic.displayName("TVN24 BIS ᴴᴰ"))
        assertEquals("KANAŁY TVN PLAYER", LangTagLogic.stripLeadingTag(CatBundleLogic.display("PL| KANAŁY TVN PLAYER ᵁᴴᴰ")))
    }

    private fun channel(id: String, title: String, group: String): Item =
        Item(id, Kind.LIVE, title, null, "https://example.org/live/$id", null, group)
}
