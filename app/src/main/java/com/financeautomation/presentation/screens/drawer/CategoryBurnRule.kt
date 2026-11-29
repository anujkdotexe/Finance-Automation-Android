package com.financeautomation.presentation.screens.drawer

import com.financeautomation.domain.usecase.LivingBurn

/** True for the categories the shared living burn rule leaves out whatever the settings say. */
internal fun isAlwaysLeftOutOfBurn(categoryName: String): Boolean = LivingBurn.isExcluded(categoryName, emptySet())
