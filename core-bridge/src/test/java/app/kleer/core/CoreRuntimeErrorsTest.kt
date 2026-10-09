package app.kleer.core
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
class CoreRuntimeErrorsTest {
    @Test fun runtimeErrorsAreWhitelistedAndDoNotExposeNativeDetails() {
        val root = Json.parseToJsonElement("""{"runtimeErrors":[{"operation":"STORAGE","category":"STORAGE","key":"profile"},{"operation":"LIBRARY","category":"INVALID_INPUT","key":"library-action"},{"operation":"fixture-secret-token","category":"fixture-secret-token","key":"fixture-secret-token"}]}""").jsonObject
        val errors = CoreProjection.project(root).errors
        assertEquals(2, errors.size)
        assertEquals(CoreOperation.STORAGE, errors.first().operation)
        assertEquals(CoreErrorCategory.STORAGE, errors.first().category)
        assertFalse(errors.toString().contains("fixture-secret-token"))
    }
}
