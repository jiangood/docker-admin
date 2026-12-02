import React from 'react'
import {Alert, Button, Col, Progress, Row, Space, Spin, Statistic, Typography} from 'antd'
import {ReloadOutlined} from '@ant-design/icons'
import {HttpClient} from '@jiangood/open-admin'
import {formatBytes, formatClock, formatPercent, toNumber, usageColor} from './utils'

/**
 * 「监控」页签的轮询间隔：每次请求都会让后端现采一轮 docker stats（dockerd 内部要采两次样本，
 * 约 1 秒），所以不要设得太小；只在本页签挂载且页面可见时轮询。
 */
const POLL_INTERVAL = 5 * 1000

/**
 * 容器实时用量（等价于 {@code docker stats <容器>}）：CPU / 内存 / 网络 I/O / 块 I/O / PID。
 * <p>
 * 与主机详情「监控」页签一样现采现看，不落库；页签开了 destroyOnHidden，切走即卸载并停掉轮询。
 * 采集失败只在页签里就地提示，不弹全局错误。
 */
export default class extends React.Component {

    state = {
        usage: null,
        loading: false,
        error: null,
        updatedAt: null,
    }

    /** 轮询定时器 */
    timer = null

    /** 是否有正在进行的采集请求：stats 本身要等约 1 秒，避免轮询把请求堆起来 */
    requesting = false

    /** 组件是否仍挂载：请求返回时用来跳过已经无用的 setState */
    alive = false

    componentDidMount() {
        this.alive = true
        if (this.canCollect()) {
            this.load()
            this.startPolling()
        }
    }

    componentDidUpdate(prevProps) {
        const {running, hostId, containerId} = this.props
        if (prevProps.running === running
            && prevProps.hostId === hostId
            && prevProps.containerId === containerId) {
            return
        }
        this.stopPolling()
        if (this.canCollect()) {
            this.setState({usage: null, error: null})
            this.load()
            this.startPolling()
        } else {
            this.requesting = false
            this.setState({usage: null, error: null, loading: false})
        }
    }

    componentWillUnmount() {
        this.alive = false
        this.stopPolling()
    }

    canCollect = () => {
        const {running, hostId, containerId} = this.props
        return !!running && !!hostId && !!containerId
    }

    startPolling = () => {
        this.timer = setInterval(() => {
            if (!document.hidden) {
                this.load()
            }
        }, POLL_INTERVAL)
    }

    stopPolling = () => {
        if (this.timer) {
            clearInterval(this.timer)
            this.timer = null
        }
    }

    /** 采集一次。上一次请求还没回来时直接跳过。 */
    load = () => {
        const {hostId, containerId} = this.props
        if (!this.canCollect() || this.requesting) {
            return
        }
        this.requesting = true
        this.setState({loading: true})
        HttpClient.get('admin/container/stats', {hostId, containerId}, {toastError: false})
            .then(rs => {
                if (!this.alive) {
                    return
                }
                this.setState({
                    usage: rs.data,
                    error: null,
                    updatedAt: (rs.data && rs.data.collectedAt) || Date.now(),
                })
            })
            .catch(e => {
                if (this.alive) {
                    this.setState({error: e.message || '采集失败'})
                }
            })
            .finally(() => {
                this.requesting = false
                if (this.alive) {
                    this.setState({loading: false})
                }
            })
    }

    renderMetrics = usage => {
        const cpuPercent = usage.cpuPercent
        const memPercent = usage.memPercent
        const netText = usage.netRx == null && usage.netTx == null
            ? '-'
            : `↓ ${formatBytes(usage.netRx)}　↑ ${formatBytes(usage.netTx)}`
        const blockText = usage.blockRead == null && usage.blockWrite == null
            ? '-'
            : `读 ${formatBytes(usage.blockRead)}　写 ${formatBytes(usage.blockWrite)}`

        return <Row gutter={[24, 24]}>
            <Col xs={24} md={8}>
                <Statistic title='CPU 使用率'
                           value={cpuPercent == null ? '-' : toNumber(cpuPercent).toFixed(1)}
                           suffix={cpuPercent == null ? null : '%'}/>
                <Progress percent={cpuPercent == null ? 0 : Math.min(100, toNumber(cpuPercent))}
                          showInfo={false} size='small'
                          strokeColor={cpuPercent == null ? '#d9d9d9' : usageColor(cpuPercent)}/>
                <Typography.Text type='secondary' style={{fontSize: 12}}>
                    按核计，100% = 占满一个 CPU 核
                </Typography.Text>
            </Col>
            <Col xs={24} md={8}>
                <Statistic title='内存使用' value={formatBytes(usage.memUsage)}
                           suffix={usage.memLimit ? `/ ${formatBytes(usage.memLimit)}` : null}/>
                <Progress percent={memPercent == null ? 0 : Math.min(100, toNumber(memPercent))}
                          showInfo={false} size='small'
                          strokeColor={memPercent == null ? '#d9d9d9' : usageColor(memPercent)}/>
                <Typography.Text type='secondary' style={{fontSize: 12}}>
                    占上限 {formatPercent(memPercent)}
                </Typography.Text>
            </Col>
            <Col xs={24} md={8}>
                <Statistic title='PID' value={usage.pids == null ? '-' : usage.pids}/>
                <Typography.Text type='secondary' style={{fontSize: 12}}>
                    容器内进程数
                </Typography.Text>
            </Col>
            <Col xs={24} md={12}>
                <Statistic title='网络 I/O（累计）' value={netText}/>
            </Col>
            <Col xs={24} md={12}>
                <Statistic title='块 I/O（累计）' value={blockText}/>
            </Col>
        </Row>
    }

    render() {
        const {running, hostId} = this.props
        const {usage, loading, error, updatedAt} = this.state

        if (!hostId) {
            return <Alert type='warning' showIcon title='缺少主机信息，无法采集实时用量'/>
        }
        if (!running) {
            return <Alert type='warning' showIcon title='容器未运行，没有实时用量'
                          description='启动容器后回到本页签，即可看到 docker stats 的实时数据。'/>
        }

        const collectError = error || (usage && usage.error)

        // 不要再套固定高度 + overflowY: auto 的内滚动容器：里面 Row 的 gutter 是负边距
        // （左右各 -12px），配合两轴滚动容器会多出一条横向滚动条，且滚动到的都是空的列内边距。
        // 高度由外层 FillSpace 撑满，内容超过一屏时跟随页面一起滚动。
        return <div>
            <div style={{
                display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                gap: 12, marginBottom: 16,
            }}>
                <Typography.Text type='secondary' style={{fontSize: 12}}>
                    {updatedAt ? `更新于 ${formatClock(updatedAt)}` : '正在采集'}
                    {' · 每 5 秒自动刷新'}
                </Typography.Text>
                <Space size={8}>
                    {loading && <Spin size='small'/>}
                    <Button size='small' icon={<ReloadOutlined/>} onClick={this.load}>刷新</Button>
                </Space>
            </div>

            {collectError
                ? <Alert type='warning' showIcon title='实时用量采集失败' description={collectError}/>
                : (!usage
                    ? <div className='text-center' style={{padding: '48px 0'}}><Spin/></div>
                    : <>
                        {this.renderMetrics(usage)}
                        <Typography.Paragraph type='secondary' style={{fontSize: 12, marginTop: 24, marginBottom: 0}}>
                            数据等价于在宿主机执行 docker stats，网络与块 I/O 为容器启动以来的累计值；
                            内存用量已按 docker stats 口径扣除可回收的 inactive_file。
                        </Typography.Paragraph>
                    </>)}
        </div>
    }
}
