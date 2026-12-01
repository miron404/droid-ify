package com.looker.droidify.datastore.model

enum class DateFormatOption(val pattern: String?) {
    DEFAULT(null),
    DAY_MONTH_YEAR("dd.MM.yyyy"),
    MONTH_DAY_YEAR("MM/dd/yyyy"),
    YEAR_MONTH_DAY("yyyy-MM-dd"),
}
