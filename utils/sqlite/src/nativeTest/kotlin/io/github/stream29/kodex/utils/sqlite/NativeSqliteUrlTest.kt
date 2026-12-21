package io.github.stream29.kodex.utils.sqlite

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val nativeSqliteUrlTest by testSuite {
    test("formats POSIX, percent-encoded, and Windows drive paths without prepending slash to drive letter") {
        assertEquals(
            "sqlite:/tmp/dir with spaces/a%25b%3Fc%23d.db",
            formatSqlx4kFileUrl("/tmp/dir with spaces/a%b?c#d.db"),
        )
        assertEquals(
            "sqlite:C:/Users/Alice/AppData/Local/kodex/cache%251/client-cache.db",
            formatSqlx4kFileUrl("""C:\Users\Alice\AppData\Local\kodex\cache%1\client-cache.db"""),
        )
        assertEquals(
            "sqlite:////server/share/kodex/client.db",
            formatSqlx4kFileUrl("""\\server\share\kodex\client.db"""),
        )
    }
}
