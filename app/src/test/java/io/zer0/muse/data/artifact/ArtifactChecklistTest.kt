package io.zer0.muse.data.artifact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtifactChecklistTest {
    @Test
    fun createsChecklistFromListAndSkipsFencedCode() {
        val reply = """
            ## Plan
            First do the following.
            1. First task
            - [x] Second task
            ~~~bash
            - skip code
            ~~~
            * Third task
        """.trimIndent()

        assertEquals(
            listOf(
                ArtifactChecklistItem("First task"),
                ArtifactChecklistItem("Second task", checked = true),
                ArtifactChecklistItem("Third task"),
            ),
            ArtifactChecklist.initialItems(reply),
        )
    }

    @Test
    fun preservesDuplicateItemsAndComparesCheckboxChanges() {
        val item = ArtifactChecklistItem("Keep")
        val before = ArtifactChecklistVersion(1L, listOf(item, item))
        val after = ArtifactChecklistVersion(2L, listOf(item, item.copy(checked = true)))
        val checklist = ArtifactChecklist(listOf(before, after))

        assertEquals(checklist, ArtifactChecklist.decode(checklist.encode()))
        assertEquals(after.items, ArtifactChecklist.editedItems(after.markdown()))
        assertEquals(listOf(item.copy(checked = true)), after.changesFrom(before).added)
        assertEquals(listOf(item), after.changesFrom(before).removed)
        assertNull(ArtifactChecklist.decode("""{"versions":[]}"""))
    }
}
