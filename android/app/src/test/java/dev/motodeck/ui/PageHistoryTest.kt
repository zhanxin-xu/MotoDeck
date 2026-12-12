// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PageHistoryTest {
    private val allBrands = Page.SelectModel()
    private val kove = Page.SelectModel("凯越")
    private val add = Page.Connect(ConnectMode.Add("thinkerride"))

    @Test fun backThroughBrandAndGarage() {
        var path = PageHistory().open(Page.Garage).open(allBrands).open(kove).open(add)
        for (expected in listOf(add, kove, allBrands, Page.Garage, Page.Main)) {
            assertEquals(expected, path.current)
            if (expected == Page.Garage) assertEquals(Page.Main, path.content)
            path = path.back()
        }
        assertEquals(Page.Main, path.current)
    }

    @Test fun directSearchDoesNotInventBrandOrGarage() {
        val search = PageHistory().open(allBrands).open(add).back()
        assertEquals(allBrands, search.current)
        assertEquals(Page.Main, search.back().current)
    }

    @Test fun rebindReturnsToVehicleAndGarageOnSettings() {
        val vehicle = Page.VehicleSettings("test")
        val path = PageHistory().open(Page.Settings).open(Page.Garage).open(vehicle)
            .open(Page.Connect(ConnectMode.Rebind("test")))
        assertEquals(vehicle, path.back().current)
        val garage = path.back().back()
        assertEquals(Page.Garage, garage.current)
        assertEquals(Page.Settings, garage.content)
        assertEquals(Page.Settings, garage.back().current)
        assertEquals(Page.Main, garage.back().back().current)
    }

    @Test fun successClearsHistoryAndCompletedGuideStaysClosed() {
        val path = PageHistory(listOf(Page.Guide)).open(allBrands)
        assertEquals(Page.Main, path.back().current)
        assertEquals(listOf(Page.Main), path.open(kove).open(add).open(Page.Main).pages)
        assertEquals(listOf(Page.Main), PageHistory().open(Page.Garage).open(allBrands).open(add).open(Page.Main).pages)
    }
}
