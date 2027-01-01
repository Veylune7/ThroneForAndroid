package io.nekohasekai.sagernet.shizuku;

interface IKeepAliveService {
    void destroy() = 16777114;
    String queryKeepAliveStatus() = 1;
    String applyKeepAlive() = 2;
}
