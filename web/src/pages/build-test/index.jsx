import {Alert, Button, Card, Col, Drawer, Form, Input, message, Modal, Row, Select, Tooltip} from 'antd'
import React from 'react'
import {
    CloudUploadOutlined,
    FileTextOutlined,
    QuestionCircleOutlined,
    ReloadOutlined,
    StopOutlined
} from '@ant-design/icons'
import {getToken, HttpClient, Page, Perm, PermUtils} from '@jiangood/open-admin'
import CodeMirrorEditor from '../../components/CodeMirrorEditor'
import FillLayout from '../../components/FillLayout'
import FieldGitRepository from '../../components/FieldGitRepository'
import LogView from '../../components/LogView'
import {normalizeRelativePath} from '../../buildPath'

/**
 * Dockerfile 编辑器：直接放在 {@code Form.Item} 里，负责把表单注入的 value / onChange 转发给 CodeMirrorEditor，
 * 外层 FillLayout 只负责占满首屏剩余高度（高度来自布局测量，首帧是保底值、量完会变）。
 */
function DockerfileEditor({value, onChange}) {
    return <FillLayout minHeight={480}>
        {({height}) => <CodeMirrorEditor mode='dockerfile' height={height}
                                         value={value} onChange={onChange}
                                         placeholder={'FROM alpine:3.20\nRUN echo hello'}/>}
    </FillLayout>
}

/**
 * 构建测试：以 Git 仓库为上下文，用粘贴的 Dockerfile 覆盖后，在默认构建节点本地构建镜像（不推送）。
 * <p>
 * 布局：左侧整块留给 Dockerfile 编辑，右侧是仓库 / 镜像 / 读写与构建等操作。
 */
export default class extends React.Component {

    state = {
        logId: null,
        logVisible: false,
        submitting: false,
        reading: false,
        writeOpen: false,
        writing: false,
        // 后端当前运行中的构建任务 logId，用于禁用「构建」并显示「取消构建」
        runningLogId: null,
        cancelling: false,
        registryOptions: [],
        hostOptions: [],
    }

    formRef = React.createRef()

    writeFormRef = React.createRef()

    componentDidMount() {
        this.refreshRunning()
        HttpClient.get('admin/registry/options').then(rs => this.setState({registryOptions: rs.data || []}))
        HttpClient.get('admin/host/options').then(rs => this.setState({hostOptions: rs.data || []}))
    }

    componentWillUnmount() {
        this.stopPolling()
    }

    /**
     * 查询后端是否有构建在运行。构建测试不落库，刷新页面后只能问后端。
     */
    refreshRunning = () => {
        if (!PermUtils.hasPermission('build-test:build')) {
            return
        }
        HttpClient.get('admin/build-test/running').then(rs => {
            const runningLogId = rs.data || null
            this.setState(state => ({
                runningLogId,
                // 运行中的任务日志可直接查看，刷新页面后借此恢复入口
                logId: runningLogId || state.logId,
            }))
            if (runningLogId) {
                this.startPolling()
            } else {
                this.stopPolling()
            }
        })
    }

    /**
     * 构建期间轮询运行状态：任务结束（含被取消）后自动恢复「构建」按钮。
     */
    startPolling = () => {
        if (!this.timer) {
            this.timer = setInterval(this.refreshRunning, 3000)
        }
    }

    stopPolling = () => {
        if (this.timer) {
            clearInterval(this.timer)
            this.timer = null
        }
    }

    onFinish = values => {
        this.setState({submitting: true})
        HttpClient.post('admin/build-test/build', {
            ...values,
            context: normalizeRelativePath(values.context),
        }).then(rs => {
            message.success(rs.message || '构建已开始')
            this.setState({logId: rs.data, runningLogId: rs.data, logVisible: true})
            this.startPolling()
        }).catch(() => {
            // 可能是并发提交被拒，刷新一下运行状态，避免按钮状态与实际不一致
            this.refreshRunning()
        }).finally(() => this.setState({submitting: false}))
    }

    /**
     * 取消构建。docker 构建阶段立即中断；正在克隆代码时需等克隆结束才会跳过镜像构建。
     */
    cancelBuild = () => {
        const {runningLogId} = this.state
        Modal.confirm({
            title: '取消构建',
            content: '将中断当前构建测试。若正在下载代码，需要等下载结束才会真正停止；已产生的构建缓存不会清理。',
            okText: '取消构建',
            okButtonProps: {danger: true},
            cancelText: '继续构建',
            onOk: () => {
                this.setState({cancelling: true})
                return HttpClient.post('admin/build-test/cancel', null, {logId: runningLogId})
                    .then(rs => {
                        message.success(rs.message || '已请求取消构建')
                        this.refreshRunning()
                    })
                    .finally(() => this.setState({cancelling: false}))
            },
        })
    }

    /**
     * 克隆 Git 仓库并读取构建上下文目录下的 Dockerfile，回填到编辑框。
     */
    readRepositoryDockerfile = e => {
        e.preventDefault()
        const form = this.formRef.current
        const gitUrl = form?.getFieldValue('gitUrl')
        if (!gitUrl) {
            message.warning('请先填写 Git 仓库地址')
            return
        }
        this.setState({reading: true})
        HttpClient.get('admin/build-test/read-dockerfile', {
            gitUrl,
            context: normalizeRelativePath(form?.getFieldValue('context')),
        }).then(rs => {
            this.formRef.current?.setFieldsValue({dockerfileText: rs.data})
            message.success('已读取仓库中的 Dockerfile')
        }).finally(() => this.setState({reading: false}))
    }

    /**
     * 打开写入仓库的确认弹窗，先校验必填项。
     */
    openWriteModal = () => {
        const form = this.formRef.current
        if (!form?.getFieldValue('gitUrl')) {
            message.warning('请先填写 Git 仓库地址')
            return
        }
        if (!form.getFieldValue('dockerfileText')) {
            message.warning('请先填写 Dockerfile 内容')
            return
        }
        this.setState({writeOpen: true})
    }

    /**
     * 将编辑后的 Dockerfile 提交并推送到 Git 仓库。
     */
    submitWrite = () => {
        const values = this.formRef.current.getFieldsValue()
        const writeValues = this.writeFormRef.current?.getFieldsValue()
        this.setState({writing: true})
        HttpClient.post('admin/build-test/write-dockerfile', {
            gitUrl: values.gitUrl,
            dockerfileText: values.dockerfileText,
            commitMessage: writeValues?.commitMessage,
            branch: writeValues?.branch,
            context: normalizeRelativePath(values.context),
        }).then(rs => {
            message.success(rs.message || 'Dockerfile 已推送到仓库')
            this.setState({writeOpen: false})
        }).finally(() => this.setState({writing: false}))
    }

    /**
     * 构建上下文失焦时去掉前导 /，与项目配置保持一致。
     */
    handleContextBlur = () => {
        const form = this.formRef.current
        if (form) {
            form.setFieldsValue({context: normalizeRelativePath(form.getFieldValue('context'))})
        }
    }

    render() {
        const {logId, logVisible, submitting, reading, writeOpen, writing, runningLogId, cancelling, registryOptions, hostOptions} = this.state

        return <Page padding>
            <Form ref={this.formRef} layout='vertical' preserve={false} onFinish={this.onFinish}>
                <Row gutter={16}>
                    <Col xs={24} lg={16} xl={17}>
                        <Card title='Dockerfile'
                              extra={
                                  <Tooltip placement='left' title={
                                      <>
                                          <div>以 Git 仓库为构建上下文（可配置子目录），粘贴的 Dockerfile 会覆盖该目录中的同名文件。</div>
                                          <div className='mt-1'>使用「主机」中标记为构建节点的主机进行本地构建，不推送到注册中心。</div>
                                      </>
                                  }>
                                      <QuestionCircleOutlined style={{color: getToken().colorTextSecondary, cursor: 'help'}}/>
                                  </Tooltip>
                              }>
                            <Form.Item name='dockerfileText' style={{marginBottom: 0}}
                                       rules={[{required: true, message: '请粘贴 Dockerfile 内容'}]}>
                                <DockerfileEditor/>
                            </Form.Item>
                        </Card>
                    </Col>

                    <Col xs={24} lg={8} xl={7}>
                        <div className='gap-4' style={{display: 'flex', flexDirection: 'column'}}>
                            <Card title='构建配置'
                                  extra={logId ? (
                                      <Button type='link' size='small' icon={<FileTextOutlined/>}
                                              onClick={() => this.setState({logVisible: true})}>
                                          查看日志
                                      </Button>
                                  ) : null}>
                                <Form.Item label='Git 仓库地址' name='gitUrl'
                                           rules={[{required: true, message: '请输入 Git 仓库地址'}]}
                                           tooltip='可直接输入地址，也可从「设置-代码源」的仓库列表中选择；凭据按地址主机自动匹配代码源'>
                                    <FieldGitRepository/>
                                </Form.Item>

                                <Form.Item label='构建上下文' name='context'
                                           tooltip='发给 Docker 的构建目录，决定 COPY 的根目录与 .dockerignore 的生效位置；粘贴的 Dockerfile 会写入该目录；相对仓库根目录，不要以 / 开头，留空表示仓库根目录'>
                                    <Input placeholder='留空 = 仓库根目录，如 admin'
                                           onBlur={this.handleContextBlur}/>
                                </Form.Item>

                                <Form.Item label='构建主机' name='hostId' tooltip='留空使用系统默认构建主机'>
                                    <Select allowClear showSearch optionFilterProp='label' options={hostOptions} placeholder='系统默认构建主机'/>
                                </Form.Item>

                                <Form.Item label='基础镜像注册中心' name='registryId' tooltip='用于访问私有基础镜像；留空使用系统默认注册中心'>
                                    <Select allowClear showSearch optionFilterProp='label' options={registryOptions} placeholder='系统默认注册中心'/>
                                </Form.Item>

                                <Form.Item label='镜像名' name='targetImage' initialValue='temp:latest'
                                           tooltip='本地镜像名:标签，可修改'>
                                    <Input placeholder='temp:latest'/>
                                </Form.Item>

                                <Perm code='build-test:build'>
                                    <Tooltip placement='left'
                                             title={runningLogId ? '已有构建测试任务正在运行，可在日志抽屉中取消' : ''}>
                                        <Button type='primary' block htmlType='submit'
                                                loading={submitting} disabled={!!runningLogId}>
                                            {runningLogId ? '构建中…' : '构建'}
                                        </Button>
                                    </Tooltip>
                                </Perm>
                            </Card>

                            <Card title='Dockerfile 操作'>
                                <div className='gap-2' style={{display: 'flex', flexDirection: 'column'}}>
                                    <Perm code='build-test:view'>
                                        <Button block icon={<ReloadOutlined/>}
                                                loading={reading} onClick={this.readRepositoryDockerfile}>
                                            读取仓库 Dockerfile
                                        </Button>
                                    </Perm>
                                    <Perm code='build-test:write'>
                                        <Button block icon={<CloudUploadOutlined/>} onClick={this.openWriteModal}>
                                            写入仓库 Dockerfile
                                        </Button>
                                    </Perm>
                                </div>
                            </Card>
                        </div>
                    </Col>
                </Row>
            </Form>

            <Drawer title='构建日志' size={860} open={logVisible}
                    mask={{closable: false}}
                    extra={runningLogId ? (
                        <Perm code='build-test:build'>
                            <Button danger size='small' icon={<StopOutlined/>}
                                    loading={cancelling} onClick={this.cancelBuild}>
                                取消构建
                            </Button>
                        </Perm>
                    ) : null}
                    onClose={() => this.setState({logVisible: false})}>
                {logVisible && logId
                    ? <LogView key={logId} url={'/admin/ws/task-log/' + logId} websocket={true}/>
                    : null}
            </Drawer>

            <Modal title='写入仓库 Dockerfile'
                   open={writeOpen}
                   confirmLoading={writing}
                   okText='提交并推送'
                   onOk={this.submitWrite}
                   onCancel={() => this.setState({writeOpen: false})}
                   destroyOnHidden>
                <Alert type='warning' showIcon className='mb-4'
                       title='将编辑器的内容写入仓库根目录的 Dockerfile，并提交推送'
                       description='凭据按 Git 仓库地址主机自动匹配代码源；推送会直接修改远程仓库，请确认内容无误。'/>
                <Form ref={this.writeFormRef} layout='vertical'>
                    <Form.Item label='目标分支' name='branch'
                               tooltip='留空使用仓库默认分支；填写后需为仓库中已存在的分支'>
                        <Input placeholder='留空使用仓库默认分支，如 main'/>
                    </Form.Item>
                    <Form.Item label='提交说明' name='commitMessage'
                               initialValue='chore: 更新 Dockerfile' style={{marginBottom: 0}}>
                        <Input.TextArea rows={2} placeholder='chore: 更新 Dockerfile'/>
                    </Form.Item>
                </Form>
            </Modal>
        </Page>
    }
}
