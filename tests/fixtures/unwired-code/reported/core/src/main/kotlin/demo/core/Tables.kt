package demo.core

// Regression (kotlin-language-server corpus): a table DSL registers each property it
// initializes through a member of the base class; the property is never read.
abstract class Table(val tableName: String) {
    private val indexes = mutableListOf<String>()

    protected fun index(name: String): String = name.also { indexes += it }

    fun ddl(): String = "CREATE TABLE $tableName; " + indexes.joinToString("; ") { "CREATE INDEX $it" }
}

object Users : Table("users") {
    val byName = index("users_by_name")
}
