package eu.coredo.flipcalls

import eu.coredo.flipcalls.PhotoPick.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoPickTest {
    private fun px(side: Int) = side.toLong() * side

    @Test fun appPictureBeatsALargerContactWithTheSameName() {   // 2026-12-22 22:04, Telegram, caller not a contact
        assertEquals(Source.APP, PhotoPick.pick(app = px(106), link = null, nameOnApp = null, name = px(288), phoneApp = false))
    }

    @Test fun theSharperOfAppAndLinkedContact() {   // both are surely the caller
        assertEquals(Source.LINK, PhotoPick.pick(px(192), px(720), null, null, false))
        assertEquals(Source.APP, PhotoPick.pick(px(720), px(192), null, null, false))
        assertEquals(Source.APP, PhotoPick.pick(px(200), px(200), null, null, false))
        assertEquals(Source.LINK, PhotoPick.pick(null, px(96), null, null, false))
    }

    @Test fun byNameOnlyWhenTheContactIsOnTheApp() {
        assertEquals(Source.NAME_ON_APP, PhotoPick.pick(null, null, px(288), null, false))
        assertNull(PhotoPick.pick(null, null, null, px(288), phoneApp = false))   // someone else with that name
    }

    @Test fun thePhoneAppNamesAreContacts() {
        assertEquals(Source.NAME, PhotoPick.pick(null, null, null, px(288), phoneApp = true))
    }

    @Test fun nothingSure() {
        assertNull(PhotoPick.pick(null, null, null, null, false))
    }
}
