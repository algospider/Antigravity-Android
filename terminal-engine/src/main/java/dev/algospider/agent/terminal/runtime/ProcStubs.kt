package dev.algospider.agent.terminal.runtime

/**
 * Synthetic /proc stubs bound into Ubuntu PRoot so tools such as Node.js, Python, ps, apt, and libgcrypt work cleanly
 * on Android kernels that restrict /proc/stat, /proc/vmstat, and fips.
 */
object ProcStubs {

    const val FIPS_ENABLED: String = "0\n"
    const val CGROUP: String = "0::/\n"
    const val LOADAVG: String = "0.12 0.07 0.02 2/165 765\n"
    const val UPTIME: String = "124.08 932.80\n"
    const val VERSION: String =
        "Linux version 6.2.1 (proot@antigravity) (gcc (GCC) 12.2.1, GNU ld 2.40) #1 SMP PREEMPT_DYNAMIC aarch64\n"
    const val CAP_LAST_CAP: String = "40\n"
    const val INOTIFY_MAX_USER_WATCHES: String = "8192\n"
    const val PCI_DEVICES: String = ""
    const val OVERFLOW_UID_GID: String = "65534\n"

    fun buildDynamicStat(cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 32)): String {
        val count = cpuCores.coerceIn(1, 32)
        return buildString {
            appendLine("cpu  1957 0 2877 93280 262 342 254 87 0 0")
            for (core in 0 until count) {
                appendLine("cpu$core 120 0 240 11500 24 12 4 9 0 0")
            }
            appendLine("intr 127541 38 290 0 0 0 0 4 0 1 0 0 25329 258 0 5777 277 0 0")
            appendLine("ctxt 140223")
            appendLine("btime 1680020856")
            appendLine("processes 772")
            appendLine("procs_running 2")
            appendLine("procs_blocked 0")
            appendLine("softirq 75663 0 5903 6 25375 10774 0 243 11685 0 21677")
        }
    }

    val STAT: String
        get() = buildDynamicStat()

    val VMSTAT: String =
        """
        nr_free_pages 1743136
        nr_zone_inactive_anon 179281
        nr_zone_active_anon 7183
        nr_zone_inactive_file 22858
        nr_zone_active_file 51328
        nr_zone_unevictable 642
        nr_zone_write_pending 0
        nr_mlock 0
        nr_bounce 0
        nr_zspages 0
        nr_free_cma 0
        numa_hit 1259626
        numa_miss 0
        numa_foreign 0
        numa_interleave 720
        numa_local 1259626
        numa_other 0
        nr_inactive_anon 179281
        nr_active_anon 7183
        nr_inactive_file 22858
        nr_active_file 51328
        nr_unevictable 642
        nr_slab_reclaimable 8091
        nr_slab_unreclaimable 7804
        nr_isolated_anon 0
        nr_isolated_file 0
        workingset_nodes 0
        workingset_refault_anon 0
        workingset_refault_file 0
        workingset_activate_anon 0
        workingset_activate_file 0
        workingset_restore_anon 0
        workingset_restore_file 0
        workingset_nodereclaim 0
        nr_anon_pages 7723
        nr_mapped 8905
        nr_file_pages 253569
        nr_dirty 0
        nr_writeback 0
        nr_writeback_temp 0
        nr_shmem 178741
        nr_shmem_hugepages 0
        nr_shmem_pmdmapped 0
        nr_file_hugepages 0
        nr_file_pmdmapped 0
        nr_anon_transparent_hugepages 1
        nr_vmscan_write 0
        nr_vmscan_immediate_reclaim 0
        nr_dirtied 0
        nr_written 0
        nr_throttled_written 0
        nr_kernel_misc_reclaimable 0
        nr_foll_pin_acquired 0
        nr_foll_pin_released 0
        nr_kernel_stack 2780
        nr_page_table_pages 344
        nr_sec_page_table_pages 0
        nr_swapcached 0
        pgpromote_success 0
        pgpromote_candidate 0
        nr_dirty_threshold 356564
        nr_dirty_background_threshold 178064
        pgpgin 890508
        pgpgout 0
        pswpin 0
        pswpout 0
        pgalloc_dma 272
        pgalloc_dma32 261
        pgalloc_normal 1328079
        pgalloc_movable 0
        pgalloc_device 0
        allocstall_dma 0
        allocstall_dma32 0
        allocstall_normal 0
        allocstall_movable 0
        allocstall_device 0
        pgskip_dma 0
        pgskip_dma32 0
        pgskip_normal 0
        pgskip_movable 0
        pgskip_device 0
        pgfree 3077011
        pgactivate 0
        pgdeactivate 0
        pglazyfree 0
        pgfault 176973
        pgmajfault 488
        pglazyfreed 0
        pgrefill 0
        pgreuse 19230
        pgsteal_kswapd 0
        pgsteal_direct 0
        pgsteal_khugepaged 0
        pgdemote_kswapd 0
        pgdemote_direct 0
        pgdemote_khugepaged 0
        pgscan_kswapd 0
        pgscan_direct 0
        pgscan_khugepaged 0
        pgscan_direct_throttle 0
        pgscan_anon 0
        pgscan_file 0
        pgsteal_anon 0
        pgsteal_file 0
        zone_reclaim_failed 0
        pginodesteal 0
        slabs_scanned 0
        kswapd_inodesteal 0
        kswapd_low_wmark_hit_quickly 0
        kswapd_high_wmark_hit_quickly 0
        pageoutrun 0
        pgrotated 0
        drop_pagecache 0
        drop_slab 0
        oom_kill 0
        numa_pte_updates 0
        numa_huge_pte_updates 0
        numa_hint_faults 0
        numa_hint_faults_local 0
        numa_pages_migrated 0
        pgmigrate_success 0
        pgmigrate_fail 0
        thp_migration_success 0
        thp_migration_fail 0
        thp_migration_split 0
        compact_migrate_scanned 0
        compact_free_scanned 0
        compact_isolated 0
        compact_stall 0
        compact_fail 0
        compact_success 0
        compact_daemon_wake 0
        compact_daemon_migrate_scanned 0
        compact_daemon_free_scanned 0
        htlb_buddy_alloc_success 0
        htlb_buddy_alloc_fail 0
        cma_alloc_success 0
        cma_alloc_fail 0
        unevictable_pgs_culled 27002
        unevictable_pgs_scanned 0
        unevictable_pgs_rescued 744
        unevictable_pgs_mlocked 744
        unevictable_pgs_munlocked 744
        unevictable_pgs_cleared 0
        unevictable_pgs_stranded 0
        thp_fault_alloc 13
        thp_fault_fallback 0
        thp_fault_fallback_charge 0
        thp_collapse_alloc 4
        thp_collapse_alloc_failed 0
        thp_file_alloc 0
        thp_file_fallback 0
        thp_file_fallback_charge 0
        thp_file_mapped 0
        thp_split_page 0
        thp_split_page_failed 0
        thp_deferred_split_page 1
        thp_split_pmd 1
        thp_scan_exceed_none_pte 0
        thp_scan_exceed_swap_pte 0
        thp_scan_exceed_share_pte 0
        thp_split_pud 0
        thp_zero_page_alloc 0
        thp_zero_page_alloc_failed 0
        thp_swpout 0
        thp_swpout_fallback 0
        balloon_inflate 0
        balloon_deflate 0
        balloon_migrate 0
        swap_ra 0
        swap_ra_hit 0
        ksm_swpin_copy 0
        cow_ksm 0
        zswpin 0
        zswpout 0
        direct_map_level2_splits 29
        direct_map_level3_splits 0
        nr_unstable 0
        """
            .trimIndent() + "\n"
}
