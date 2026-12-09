# 网络故障排查手册

模拟企业数据，用于ITPilot检索验收。

## DNS诊断

域名打不开时先用nslookup查域名。查看默认DNS服务器是否为模拟内网服务10.20.0.53，再用已知IP测试连通性。

## DHCP地址

网卡出现169.254.x.x时，检查网线和链路，再运行ipconfig /renew重新申请DHCP租约。

## Wi-Fi接入

企业Wi-Fi的SSID为ITPilot-Staff，使用企业账号完成802.1X认证。访客使用ITPilot-Guest。

## 丢包检测

在同网段先对默认网关执行ping -n 20。超过5%的丢包应记录时间、网口和设备，再提交网络工单。

## 代理设置

内网浏览器代理由IT门户统一配置。排障时核对PAC地址proxy.example.invalid/office.pac，记录是否仅浏览器受影响。
