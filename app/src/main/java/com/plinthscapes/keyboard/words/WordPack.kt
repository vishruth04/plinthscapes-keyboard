/*
 * Plinthscapes Keyboard - construction and office word pack, suggested from day one.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.plinthscapes.keyboard.words

import java.util.Locale

/** Words a Chennai construction and design firm types that general dictionaries miss or rank low. */
object WordPack {
    private val raw = """
        Plinthscapes plinth M-sand P-sand msand psand jelly aggregate blue-metal shuttering centering curing plastering
        plaster putty primer emulsion distemper waterproofing grouting grout tiling tiles vitrified granite marble kota
        Kadapa cuddapah chajja sunshade lintel parapet plinth-beam footing footings column columns beam beams slab slabs
        staircase headroom mezzanine stilt basement setback setbacks FSI FAR CMDA DTCP TNCDBR GCC panchayat patta chitta
        FMB EC encumbrance guideline-value approval approvals sanction completion-certificate occupancy OSR
        RCC PCC TMT Fe500 Fe550 rebar stirrups cover-block binding-wire concrete M20 M25 RMC ready-mix cement OPC PPC PSC
        brickwork bricks AAC fly-ash solid-block hollow-block wirecut chamber-brick masonry mason masons helper helpers
        bar-bender carpenter carpentry plumber plumbing electrician electrical conduit concealed wiring MCB DB ELCB RCCB
        earthing UPVC CPVC PVC SWR GI sump septic overhead-tank OHT borewell rainwater RWH percolation soakpit manhole
        sanitaryware CP-fittings Jaquar Hindware Kohler Cera wash-basin EWC IWC geyser exhaust ventilator louvres
        teak teakwood sal Burma-teak plywood BWP BWR MR-grade laminate veneer acrylic HDHMR MDF WPC hardware hinges
        wardrobe modular kitchen countertop backsplash false-ceiling gypsum POP cove profile spotlights downlighters
        elevation facade cladding ACP HPL louvers pergola compound-wall gate MS SS railing balustrade handrail grills
        painting texture Asian-paints Berger Nippon Dulux tile-adhesive epoxy Dr-Fixit Fosroc anti-termite
        estimate estimates quotation quotations BOQ invoice invoices GST GSTIN TDS retention advance running-bill RA-bill
        measurement measurements sqft sqm cents grounds lakh lakhs crore crores rupees labour labours contractor
        contractors subcontractor supervisor site-engineer in-charge cashbook petty-cash vendor vendors
        Ayapakkam Chennai Velachery Anna-Nagar Porur Tambaram OMR ECR Adyar Mylapore Ambattur Avadi Chromepet
        walkthrough render renders SketchUp AutoCAD Lumion D5 3D floor-plan site-visit handover snag snags punch-list
    """.trimIndent()

    /** Sorted lower-case keys with their display forms. */
    private val entries: List<Pair<String, String>> = raw.split(Regex("\\s+")).filter { it.isNotBlank() }
        .filter { '.' !in it } // a full stop ends a word while typing
        .map { it.lowercase(Locale.ROOT) to it }.distinctBy { it.first }.sortedBy { it.first }
    private val keys = entries.map { it.first }

    val size: Int get() = entries.size

    fun contains(word: String): Boolean = keys.binarySearch(word.lowercase(Locale.ROOT)) >= 0

    /** All words, for swipe typing. */
    fun all(): List<String> = entries.map { it.second }

    /** Words starting with [prefix] (at least 2 letters typed), shortest first. */
    fun completions(prefix: String, limit: Int): List<String> {
        if (prefix.length < 2) return emptyList()
        val p = prefix.lowercase(Locale.ROOT)
        var i = keys.binarySearch(p).let { if (it < 0) -it - 1 else it }
        val out = ArrayList<String>()
        while (i < keys.size && keys[i].startsWith(p)) { out += entries[i].second; i++ }
        return out.sortedBy { it.length }.take(limit)
    }
}
