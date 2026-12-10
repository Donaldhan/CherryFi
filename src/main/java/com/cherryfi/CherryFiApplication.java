package com.cherryfi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 国际化法币与数字资产金融平台核心服务启动类。
 *
 * <p>本服务以模块化单体方式实现 Account/Funds、Ledger、Payment Core、Card Issuing、
 * Treasury &amp; Reconciliation 五大核心域，Account/Funds/Ledger 共享同一个 MySQL 本地事务。</p>
 */
@EnableScheduling
@SpringBootApplication
public class CherryFiApplication {

    public static void main(String[] args) {
        SpringApplication.run(CherryFiApplication.class, args);
    }
}
