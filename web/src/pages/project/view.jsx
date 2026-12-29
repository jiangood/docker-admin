import {
  Button, Card, Descriptions, Divider, Form, Input,
  message, Modal, Popconfirm, Segmented, Select, Space, Spin, Switch, Table, Tabs, Tag, Tooltip, Typography
} from 'antd';
import React from 'react';
import {
  CheckCircleFilled,
  ClockCircleOutlined,
  CloseCircleFilled,
  EditOutlined,
  Loading3QuartersOutlined,
  MinusCircleTwoTone
} from "@ant-design/icons";
import {apiUrl, DateUtils, getToken, HttpClient, Page, PageUtils, PermUtils, ProTable, ViewText} from "@jiangood/open-admin";
import {dockerfileInContext} from "../../buildPath";
import LogView from "../../components/LogView";
import LinkButton from "../../components/LinkButton";
import {formatBytes, formatTime} from "../../components/container/utils";
import {sourceTag} from "../image/index";


export const pageMeta = {
  title: '项目详情',
};

function getIcon(key, index) {
  const iconDict = {
    PENDING: <ClockCircleOutlined key={index}/>,
    PROCESSING: <Loading3QuartersOutlined key={index} spin/>,
    SUCCESS: <CheckCircleFilled key={index} style={{color: getToken().colorSuccess}}/>,
    ERROR: <CloseCircleFilled key={index} style={{color: getToken().colorError}}/>,
    CANCEL: <MinusCircleTwoTone/>
  }
  return iconDict[key]
}

/**
 * 构建实际推送的镜像版本：开启「仅构建 latest」时 tag 里的版本号只是内部追踪用，
 * 不会推送为镜像标签，真实标签是 latest。
 * 历史记录没有 latestOnly 快照时（升级前的老数据）回退到项目当前设置。
 */
function imageVersion(row, projectLatestOnly) {
  if (!row) return ''
  const latestOnly = row.latestOnly == null ? !!projectLatestOnly : !!row.latestOnly
  return latestOnly ? 'latest' : (row.tag || '')
}

/**
 * 构建来源类型：refType 缺失的老记录用 branch 是否有值判断。
 */
function isBranchBuild(row) {
  if (!row) return false
  return row.refType ? row.refType === 'BRANCH' : !!row.branch
}

/**
 * 构建来源文案：分支构建为「分支 main」，tag 构建为「tag v1.0.0」。
 * 老记录没有 refName 时，tag 构建的 tag 即源码 tag。
 */
function refLabel(row) {
  if (!row) return '-'
  const branchBuild = isBranchBuild(row)
  const name = row.refName || (branchBuild ? row.branch : row.tag)
  const label = branchBuild ? '分支' : 'tag'
  return name ? label + ' ' + name : label
}


/**
 * 提取地址的主机标识（host[:port]，小写），与后端 CodeSourceService.hostKey 保持一致，
 * 用于判断项目与哪个代码源匹配。兼容 http(s)://、ssh://、scp 形式（user@host:path）。
 */
function hostKey(address) {
  if (!address) return null
  const value = address.trim()
  if (value.includes('://')) {
    try {
      const url = new URL(value)
      if (!url.hostname) return null
      return (url.port ? url.hostname + ':' + url.port : url.hostname).toLowerCase()
    } catch (e) {
      return null
    }
  }
  let rest = value
  const at = rest.indexOf('@')
  if (at >= 0) rest = rest.substring(at + 1)
  const slash = rest.indexOf('/')
  if (slash >= 0) rest = rest.substring(0, slash)
  const colon = rest.indexOf(':')
  if (colon >= 0 && !/^\d+$/.test(rest.substring(colon + 1))) {
    rest = rest.substring(0, colon)
  }
  rest = rest.trim()
  return rest ? rest.toLowerCase() : null
}

/**
 * 找出与项目仓库地址匹配的 GitLab 代码源；未匹配或类型不是 GitLab 时返回 null。
 * 自动配置 Webhook 只支持 GitLab，非 GitLab 项目不展示该功能。
 */
function findGitLabSource(gitUrl, codeSources) {
  const host = hostKey(gitUrl)
  if (!host) return null
  const matched = (codeSources || []).find(o => hostKey(o.data?.url) === host)
  return matched?.data?.type === 'GITLAB' ? matched : null
}


export default class extends React.Component {

  state = {
    project: null,
    showTrigger: false,
    logRow: null,
    tagOptions: [],
    branchOptions: [],
    // 可选构建主机
    buildHostOptions: [],
    // 目标注册中心选项，仅用于详情展示
    registryOptions: [],
    // 构建来源：BRANCH（分支最新代码）/ TAG（tag），默认从分支构建
    refType: 'BRANCH',
    versions: [],
    apps: [],
    // 自动配置 Webhook 的开关 loading
    webhookAutoLoading: false,
    webhookBranchLoading: false,
    // 邮件通知开关 loading
    notifyEmailLoading: false,
    // 仅构建 latest 开关 loading
    latestOnlyLoading: false,
    // 分支推送构建的分支输入框（null 表示跟随 project.webhookBranches）
    webhookBranchesText: null,
    // 修改构建分支弹窗
    branchModalOpen: false,
    // 代码源选项（含类型），用于判断当前项目能否使用 GitLab 自动配置；null 表示尚未加载
    codeSources: null
  }
  actionRef = React.createRef();
  formRef = React.createRef();
  timer = null
  // 构建历史最新一条记录的 id；只有它失败时才提供重试入口，否则表里会出现一堆重复的「重试」
  latestLogId = null
  // 是否存在构建中的记录（success 为空）；后端采用「新的覆盖旧的」，构建中也可以重试（会先停掉当前构建）
  buildProcessing = false

  componentDidMount() {
    this.id = PageUtils.currentParams().id

    this.loadProject()
    this.loadVersions()
    this.loadApps()
    if (PermUtils.hasPermission('registry:view')) {
      HttpClient.get('registry/options').then(rs => this.setState({registryOptions: rs.data || []}))
    }
    // 代码源类型决定是否展示「GitLab 自动配置」（该接口仅要求登录）
    HttpClient.get('code-source/options')
      .then(rs => this.setState({codeSources: rs.data || []}))
      .catch(() => this.setState({codeSources: []}))

    this.timer = setInterval(() => {
      if (document.hidden) return;
      this.reload()
    }, 1000 * 30)
  }

  componentWillUnmount() {
    if (this.timer) {
      clearInterval(this.timer)
    }
  }

  loadProject = () => {
    HttpClient.get('project/get', {id: this.id}).then(rs => this.setState({project: rs.data}))
  }

  loadVersions = () => {
    HttpClient.get('project/versionList', {projectId: this.id}).then(rs => this.setState({versions: rs.data || []}))
  }

  loadApps = () => {
    HttpClient.get('project/apps', {projectId: this.id}).then(rs => this.setState({apps: rs.data || []}))
  }

  reload = () => {
    this.actionRef.current?.reload()
  }

  retry = row => {
    const params = {
      projectId: row.projectId,
      buildHostId: row.buildHostId
    }
    if (row.branch) {
      // 分支构建重试：重新拉取该分支最新代码
      params.refType = 'BRANCH'
      params.branch = row.branch
    } else {
      params.refType = 'TAG'
      params.tag = row.tag
    }
    HttpClient.get("project/build", params).then(rs => {
      message.success(rs.message || '构建已开始')
      this.reload()
    })
  }

  stop = row => {
    HttpClient.get("project/stopBuild", row).then(rs => {
      message.success(rs.message || '已请求停止构建')
      this.reload()
    })
  }

  openLog = row => {
    this.setState({logRow: row})
  }

  /** 目标注册中心展示文案：绑定的注册中心地址，未绑定显示系统默认。 */
  registryLabel = () => {
    const registryId = this.state.project?.registryId
    if (!registryId) {
      return '系统默认'
    }
    const option = this.state.registryOptions.find(o => o.value === registryId)
    return option ? option.label : registryId
  }

  closeLog = () => {
    this.setState({logRow: null})
  }

  triggerPipeline = () => {
    // 远程 tag 列表已按版本倒序、分支列表已按常见主分支优先排序，故取第一项作为默认值
    HttpClient.get('project/tags', {projectId: this.id}).then(rs => {
      const options = rs.data || []
      this.setState({tagOptions: options})
      this.selectDefault('tag', options)
    })
    HttpClient.get('project/branches', {projectId: this.id}).then(rs => {
      const options = rs.data || []
      this.setState({branchOptions: options})
      this.selectDefault('branch', options)
    })
    // 构建主机列表：所有主机都可选；默认选中系统参数里的默认构建主机（未配置则不选，后端回退默认 runner）
    HttpClient.get('host/options').then(rs => {
      this.setState({buildHostOptions: rs.data || []})
    })
    HttpClient.get('host/default').then(rs => {
      this.selectValue('buildHostId', rs.data)
    })
    this.setState({showTrigger: true, refType: 'BRANCH'})
  }

  // 默认选中第一个选项；用户已选择时不再覆盖
  selectDefault = (name, options) => this.selectValue(name, options[0]?.value)

  // 默认选中指定值；值为空或用户已选择时不再覆盖
  selectValue = (name, value) => {
    const form = this.formRef.current
    if (form && value && !form.getFieldValue(name)) {
      form.setFieldsValue({[name]: value})
    }
  }

  submitTrigger = (values) => {
    const params = {...values, refType: this.state.refType}
    HttpClient.get("project/build", params).then(rs => {
      message.success(rs.message || '构建已开始')
      this.setState({showTrigger: false})
      this.reload()
      // 后端在触发时已同步落库并返回构建记录 id，这里直接打开日志弹窗，边构建边看输出
      if (rs.data) {
        this.openLog({
          id: rs.data,
          tag: values.tag || values.branch,
          latestOnly: !!this.state.project?.latestOnly
        })
      }
    })
  }

  cleanError = () => {
    HttpClient.get("project/cleanErrorLog", {id: this.state.project.id}).then(rs => {
      message.success(rs.message || '已清理失败记录')
      this.actionRef.current.reload()
    })
  }

  resetWebhook = () => {
    HttpClient.get("project/resetWebhook", {id: this.state.project.id}).then(rs => {
      message.success(rs.message || 'Webhook 地址已重置')
      this.loadProject()
    })
  }

  toggleWebhook = (checked) => {
    const id = this.state.project.id
    if (checked && !this.webhookUrl()) {
      return
    }
    this.setState({webhookAutoLoading: true})
    const request = checked
      ? HttpClient.get('project/enableWebhook', {id, hookUrl: this.webhookUrl()})
      : HttpClient.get('project/disableWebhook', {id})
    request.then(rs => {
      message.success(rs.message || (checked ? 'Webhook 已开启' : 'Webhook 已关闭'))
      this.loadProject()
    })
      .finally(() => this.setState({webhookAutoLoading: false}))
  }

  toggleBranchBuild = (checked) => {
    this.setState({webhookBranchLoading: true})
    HttpClient.get('project/setWebhookBranch', {id: this.state.project.id, enabled: checked})
      .then(rs => {
        message.success(rs.message || (checked ? '已开启分支构建' : '已关闭分支构建'))
        // 开关状态变了，丢弃未保存的输入，避免显示的配置与实际生效的不一致
        this.setState({webhookBranchesText: null})
        this.loadProject()
      })
      .finally(() => this.setState({webhookBranchLoading: false}))
  }

  toggleNotifyEmail = (checked) => {
    this.setState({notifyEmailLoading: true})
    HttpClient.get('project/setNotifyEmail', {id: this.state.project.id, enabled: checked})
      .then(rs => {
        message.success(rs.message || (checked ? '已开启构建邮件通知' : '已关闭构建邮件通知'))
        this.loadProject()
      })
      .finally(() => this.setState({notifyEmailLoading: false}))
  }

  toggleLatestOnly = (checked) => {
    // 开启会丢掉版本号标签、无法按版本回滚，先确认；关闭直接生效
    if (checked) {
      Modal.confirm({
        title: '开启「仅构建 latest」？',
        content: '开启后每次构建只推送 latest，不再保留版本号标签，无法按版本回滚或固定部署；'
          + '已固定版本号的应用会在下次构建成功后切到 latest。',
        okText: '开启',
        cancelText: '取消',
        onOk: () => this.saveLatestOnly(true)
      })
      return
    }
    this.saveLatestOnly(false)
  }

  saveLatestOnly = (checked) => {
    this.setState({latestOnlyLoading: true})
    HttpClient.get('project/setLatestOnly', {id: this.state.project.id, enabled: checked})
      .then(rs => {
        message.success(rs.message || (checked ? '已开启仅构建 latest' : '已关闭仅构建 latest'))
        this.loadProject()
      })
      .finally(() => this.setState({latestOnlyLoading: false}))
  }

  // 输入框当前值；未编辑时回退到项目配置，项目未配置时回退到默认 master,main
  branchText = () => {
    const {webhookBranchesText, project} = this.state
    if (webhookBranchesText != null) return webhookBranchesText
    return project?.webhookBranches || 'master,main'
  }

  openBranchModal = () => {
    const {project} = this.state
    this.setState({
      webhookBranchesText: project?.webhookBranches || 'master,main',
      branchModalOpen: true
    })
  }

  saveBranches = () => {
    const id = this.state.project.id
    const branches = (this.branchText() || '').trim()
    this.setState({webhookBranchLoading: true})
    HttpClient.get('project/setWebhookBranches', {id, branches})
      .then(rs => {
        message.success(rs.message || '构建分支已保存')
        this.setState({webhookBranchesText: null, branchModalOpen: false})
        this.loadProject()
      })
      .finally(() => this.setState({webhookBranchLoading: false}))
  }

  webhookUrl = () => {
    const token = this.state.project?.webhookToken
    if (!token) return ''
    return window.location.origin + apiUrl('/api/public/webhook/' + token)
  }

  columns = [
    {
      // 开始时间与耗时合成一列：第二行展示耗时，节省一列宽度
      title: '开始时间',
      dataIndex: 'createTime',
      width: 130,
      render(_, row) {
        const spent = DateUtils.friendlyTotalTime(row.timeSpend)
        return <div>
          <Tooltip title={row.createTime}>
            <span>{DateUtils.friendlyTime(row.createTime)}</span>
          </Tooltip>
          {spent && (
            <div>
              <Typography.Text type='secondary' style={{fontSize: 12}}>耗时 {spent}</Typography.Text>
            </div>
          )}
        </div>
      }
    },
    {
      // 来源（分支 / tag）与实际推送的镜像版本合成一列：tag 构建两者相同，
      // 分支构建第二行才是生成的版本号，避免「来源」和「镜像版本」各占一列
      title: '版本',
      dataIndex: 'tag',
      render: (tag, row) => {
        const branchBuild = isBranchBuild(row)
        const name = row.refName || (branchBuild ? row.branch : row.tag)
        const version = imageVersion(row, this.state.project?.latestOnly)
        const latestOnly = row.latestOnly == null ? !!this.state.project?.latestOnly : !!row.latestOnly
        // tag 构建只有「仅构建 latest」时版本号与来源不同；
        // 分支构建克隆完成前 tag 还是分支名，此时不重复展示第二行
        const showVersion = latestOnly || (branchBuild && !!version && version !== name)
        return <div>
          <div>{refLabel(row)}</div>
          {showVersion && (
            <div>
              {latestOnly
                ? <Tooltip title={`本项目仅构建 latest，本次生成的版本号 ${tag} 不会作为镜像标签推送`}>
                  <Typography.Text type='secondary' style={{fontSize: 12}}>latest</Typography.Text>
                </Tooltip>
                : <Typography.Text type='secondary' style={{fontSize: 12}}>{version}</Typography.Text>}
            </div>
          )}
        </div>
      }
    },
    {
      // 提交短 id 与提交信息合成一列：提交信息单行截断，悬停看全文、点击弹窗看完整内容
      title: '提交',
      dataIndex: 'commitId',
      render: (commitId, row) => {
        // 老记录没有 commitId：分支构建的版本号以「-提交短 id」结尾，从里面兜底提取
        const id = commitId || (row.branch ? (row.tag || '').match(/-([0-9a-f]{7,40})$/)?.[1] : null)
        return <div>
          <div>{id ? <Typography.Text copyable code style={{fontSize: 12}}>{id}</Typography.Text> : '-'}</div>
          {row.codeMessage && (
            <div>
              <ViewText value={row.codeMessage} ellipsis maxLength={36}/>
            </div>
          )}
        </div>
      }
    },
    {
      // 目录与 Dockerfile 合成一列：上下文为空表示仓库根目录，按既有约定原样展示；
      // Dockerfile 位于上下文内时去掉上下文前缀，避免与上一行重复
      title: '目录/dockerfile',
      dataIndex: 'context',
      render: (context, row) => <div>
        <div>{context || '-'}</div>
        <div>
          <Typography.Text type='secondary' style={{fontSize: 12}}>
            Dockerfile {dockerfileInContext(context, row.dockerfile)}
          </Typography.Text>
        </div>
      </div>
    },
    {
      title: '构建主机',
      dataIndex: 'buildHostName',
    },
    {
      title: '状态',
      dataIndex: 'success',
      render(_, row) {
        let key = 'PROCESSING';

        if (row.success == true) {
          key = "SUCCESS";
        } else if (row.success == false) {
          key = "ERROR"
        }
        return getIcon(key, 1);
      }
    },
    {
      title: '操作',
      dataIndex: 'option',
      valueType: 'option',
      fixed: 'right',
      render: (_, row) => {
        const isProcessing = row.success == null;
        // 仅最新一条记录失败时显示重试：列表按开始时间倒序，重试旧记录等于再触发一次同样的构建，意义不大
        const canRetry = row.success == false && row.id === this.latestLogId;
        return <Space>
          <Button size='small' onClick={() => this.openLog(row)}>日志</Button>
          {isProcessing && <Button size='small' onClick={() => this.stop(row)}>停止</Button>}
          {canRetry && (
            <Tooltip title={this.buildProcessing ? '将停止当前构建，重新开始' : null}>
              <span>
                <Button size='small' onClick={() => this.retry(row)}>重试</Button>
              </span>
            </Tooltip>
          )}
        </Space>
      }
    },
  ]

  render() {
    if (this.state.project == null) {
      return <Page padding><Spin/></Page>
    }

    const {project, showTrigger, logRow, tagOptions, branchOptions, buildHostOptions, refType} = this.state;

    return (<Page padding>

      <Card
        className='mb-4'
        title={project.name}
        extra={<Button onClick={this.triggerPipeline} type="primary">立即构建</Button>}
      >
        <Descriptions>
          <Descriptions.Item label='id'>{project.id}</Descriptions.Item>
          <Descriptions.Item label='镜像地址'>{project.imageUrl}</Descriptions.Item>
          <Descriptions.Item label='目标注册中心'>{this.registryLabel()}</Descriptions.Item>
          <Descriptions.Item label='代码源'>{project.gitUrl}</Descriptions.Item>
          <Descriptions.Item label='dockerfile'>{project.dockerfile}</Descriptions.Item>
          <Descriptions.Item label='构建上下文'>{project.context}</Descriptions.Item>
          <Descriptions.Item label='创建时间'>{project.createTime}</Descriptions.Item>
        </Descriptions>

      </Card>

      <Card className='mb-4'>
        {this.renderTabs()}
      </Card>

      <Modal open={showTrigger} title="手动触发流水线"
             destroyOnHidden={true}
             footer={null}
             onCancel={() => this.setState({showTrigger: false})}>

        <Form
          ref={this.formRef}
          onFinish={this.submitTrigger}
          labelCol={{flex: '100px'}}
          initialValues={{
            projectId: project.id
          }}
          preserve={false}>
          <Form.Item name="projectId" hidden>
          </Form.Item>
          <Form.Item label="构建来源">
            <Segmented
              value={refType}
              options={[
                {label: '分支', value: 'BRANCH'},
                {label: 'tag', value: 'TAG'}
              ]}
              onChange={v => this.setState({refType: v})}
            />
          </Form.Item>
          {refType === 'BRANCH' ? (
            <Form.Item name="branch" label="构建分支" rules={[{required: true, message: '请选择分支'}]}
                       tooltip={project.latestOnly
                         ? '使用该分支最新代码构建，仅更新 latest（不产出版本号镜像）'
                         : '使用该分支最新代码构建，镜像版本为「分支名-年月日-时分-提交 id」'}>
              <Select options={branchOptions} showSearch placeholder='请选择远程分支'/>
            </Form.Item>
          ) : (
            <Form.Item name="tag" label="构建 tag" rules={[{required: true, message: '请选择 tag'}]}
                       tooltip={project.latestOnly
                         ? '只支持 vX.Y.Z 形式的 tag；本项目仅构建 latest，该版本号不会作为镜像标签'
                         : '只支持 vX.Y.Z 形式的 tag'}>
              <Select options={tagOptions} showSearch placeholder='请选择远程 tag'/>
            </Form.Item>
          )}

          <Form.Item name="buildHostId" label="构建主机">
            <Select options={buildHostOptions} allowClear showSearch optionFilterProp="label"
                    placeholder='系统默认构建节点'/>
          </Form.Item>

          <div className='row-end'>
            <Button type='primary' htmlType="submit">确定</Button>
          </div>
        </Form>
      </Modal>

      <Modal open={!!logRow} title={'构建日志 - ' + imageVersion(logRow, project.latestOnly)}
             width={900}
             destroyOnHidden={true}
             footer={null}
             onCancel={this.closeLog}>
        {logRow
          ? <LogView url={'/api/ws/task-log/' + logRow.id} websocket={true}/>
          : null}
      </Modal>

    </Page>)
  }

  renderTabs = () => {
    const {project, versions, apps} = this.state;

    const items = [
      {
        key: 'build',
        label: '构建历史',
        children: <div className='project-build-history'>
          <ProTable
            actionRef={this.actionRef}
            toolBarRightRender={() => (
              <Button onClick={this.cleanError}>清理失败记录</Button>
            )}
            request={(params) => {
              params.projectId = project.id
              return HttpClient.get("buildLog/list", params).then(rs => {
                // 第一页的内容才是项目最新记录，用于决定「重试」按钮归属（翻页时沿用已有值）
                if (!params.page || params.page === 1) {
                  const content = rs.data?.content || []
                  this.latestLogId = content[0]?.id ?? null
                  this.buildProcessing = content.some(row => row.success == null)
                }
                return rs
              })
            }}
            columns={this.columns}
            showSearch={false}
          />
        </div>
      },
      {
        key: 'version',
        label: '版本',
        children: <Table
          size='small'
          rowKey='id'
          pagination={false}
          scroll={{x: 'max-content'}}
          dataSource={versions}
          columns={[
            {title: 'tag', dataIndex: 'tag'},
            {
              title: '完整地址', dataIndex: 'fullUrl',
              render: (v) => <Typography.Text copyable code>{v}</Typography.Text>
            },
            {title: '来源', dataIndex: 'source', width: 90, render: (s) => sourceTag(s)},
            {title: '构建时间', dataIndex: 'buildTime', width: 160, render: (v) => formatTime(v)},
            {
              title: '大小', dataIndex: 'size', width: 100,
              render: (v) => v ? formatBytes(v) : '-'
            },
            {
              title: '声明端口', dataIndex: 'exposedPorts',
              render: (list) => (list && list.length) ? list.join(', ') : '-'
            },
            {
              title: '声明卷', dataIndex: 'volumes',
              render: (list) => (list && list.length) ? list.join(', ') : '-'
            },
            {
              title: '声明环境变量', dataIndex: 'envs',
              render: (list) => (list && list.length) ? list.join(', ') : '-'
            },
          ]}
        />
      },
      {
        key: 'apps',
        label: '关联应用',
        children: <Table
          size='small'
          rowKey='id'
          pagination={false}
          dataSource={apps}
          columns={[
            {
              title: '应用', dataIndex: 'name',
              render: (name, row) => (
                <LinkButton
                  onClick={() => PageUtils.open('/app/view?id=' + row.id)}>{name}</LinkButton>
              )
            },
            {title: '主机', dataIndex: ['host', 'name']},
            {title: '版本', dataIndex: 'imageTag'}
          ]}
        />
      },
      {
        key: 'setting',
        label: '设置',
        children: this.renderSettings()
      }
    ]

    return <Tabs items={items}/>
  }

  renderSettings = () => {
    const {
      project, codeSources, webhookAutoLoading, webhookBranchLoading,
      notifyEmailLoading, latestOnlyLoading, branchModalOpen
    } = this.state
    const canSave = PermUtils.hasPermission('project:save')
    const canWebhook = PermUtils.hasPermission('project:webhook')
    const gitlabSource = findGitLabSource(project.gitUrl, codeSources)
    const sshOnly = gitlabSource?.data?.authType === 'SSH_KEY'
    const showAutoConfig = !!gitlabSource || !!project.webhookAuto
    // 未显式关闭时默认开启分支推送（兼容老数据里的 null）
    const branchEnabled = project.webhookBranch !== false
    const rowStyle = {
      display: 'flex',
      justifyContent: 'space-between',
      alignItems: 'center',
      gap: 16,
      flexWrap: 'wrap',
    }
    const titleStyle = {fontWeight: 500, marginBottom: 2}

    return <div>
      <div style={rowStyle}>
        <div style={{flex: '1 1 320px'}}>
          <div style={titleStyle}>仅构建 latest</div>
          <Typography.Text type='secondary'>
            {project.latestOnly
              ? '每次构建只推送 latest，不保留版本号标签'
              : '同时推送版本号与 latest，可按版本回滚或固定部署'}
          </Typography.Text>
        </div>
        <Switch
          checked={!!project.latestOnly}
          loading={latestOnlyLoading}
          disabled={!canSave}
          onChange={this.toggleLatestOnly}
        />
      </div>

      <Divider className='mt-3 mb-3'/>

      <div style={rowStyle}>
        <div style={{flex: '1 1 320px'}}>
          <div style={titleStyle}>邮件通知</div>
          <Typography.Text type='secondary'>
            {project.notifyEmail
              ? `构建成功或失败后发送至 ${project.createUserEmail || '项目创建人'}`
              : (project.createUserEmail
                ? '构建成功或失败后发送邮件提醒项目创建人'
                : '项目创建人尚未配置邮箱，请先在「用户管理」中补充')}
          </Typography.Text>
        </div>
        <Switch
          checked={!!project.notifyEmail}
          loading={notifyEmailLoading}
          disabled={!canSave || (!project.notifyEmail && !project.createUserEmail)}
          onChange={this.toggleNotifyEmail}
        />
      </div>

      <Divider className='mt-3 mb-3'/>

      <div style={rowStyle}>
        <div style={{flex: '1 1 320px'}}>
          <div style={titleStyle}>Webhook 地址</div>
          <Typography.Text type='secondary'>
            添加到代码仓库的 Webhook，事件勾选 Push 与 Tag push；触发构建使用系统默认节点
          </Typography.Text>
        </div>
        <Popconfirm
          title='重置 Webhook 令牌？'
          description='旧地址会立即失效，需同步更新代码仓库；若已开启 GitLab 自动配置，也会关闭并删除仓库上的 Webhook。'
          okText='重置'
          cancelText='取消'
          onConfirm={this.resetWebhook}>
          <Button disabled={!canWebhook}>重置令牌</Button>
        </Popconfirm>
      </div>
      <div style={{marginTop: 8}}>
        <Typography.Text copyable={{text: this.webhookUrl()}} code style={{wordBreak: 'break-all'}}>
          {this.webhookUrl()}
        </Typography.Text>
      </div>

      <Divider className='mt-3 mb-3'/>

      <div style={rowStyle}>
        <div style={{flex: '1 1 320px'}}>
          <div style={titleStyle}>标签推送</div>
          <Typography.Text type='secondary'>
            推送 vX.Y.Z 格式的标签时自动构建，镜像版本即标签名
          </Typography.Text>
        </div>
        <Tag color='success' style={{marginInlineEnd: 0}}>始终开启</Tag>
      </div>

      <Divider className='mt-3 mb-3'/>

      <div style={rowStyle}>
        <div style={{flex: '1 1 320px'}}>
          <div style={titleStyle}>分支推送</div>
          <Typography.Text type='secondary'>
            推送指定分支时自动构建，版本为「分支名-时间-提交 id」并更新 latest
          </Typography.Text>
        </div>
        <Switch
          checked={branchEnabled}
          disabled={!canWebhook || webhookBranchLoading}
          onChange={checked => this.toggleBranchBuild(checked)}
        />
      </div>
      {branchEnabled && (
        <div style={{marginTop: 8, display: 'flex', alignItems: 'center', gap: 4, flexWrap: 'wrap'}}>
          <Typography.Text type='secondary'>自动构建分支：</Typography.Text>
          <Typography.Text>{project.webhookBranches || 'master,main'}</Typography.Text>
          <Button
            size='small'
            type='link'
            icon={<EditOutlined/>}
            disabled={!canWebhook}
            onClick={this.openBranchModal}
          >修改</Button>
        </div>
      )}
      {project.latestOnly && (
        <div style={{marginTop: 8}}>
          <Typography.Text type='secondary' style={{fontSize: 12}}>
            已开启「仅构建 latest」：标签与分支推送都只更新 latest
          </Typography.Text>
        </div>
      )}

      {showAutoConfig && <>
        <Divider className='mt-3 mb-3'/>
        <div style={rowStyle}>
          <div style={{flex: '1 1 320px'}}>
            <div style={{...titleStyle, display: 'flex', alignItems: 'center', gap: 8}}>
              GitLab 自动配置
              <Tag color={project.webhookAuto ? 'success' : 'default'} style={{marginInlineEnd: 0}}>
                {project.webhookAuto ? '已开启' : '未开启'}
              </Tag>
            </div>
            <Typography.Text type='secondary'>
              {sshOnly
                ? '当前代码源使用 SSH 私钥，无法调用 GitLab API，请改用访问令牌或账号密码'
                : (project.webhookAuto
                  ? '已在本项目仓库创建 Webhook，关闭时会自动删除'
                  : '开启后自动在本项目仓库创建 Webhook，关闭时删除；其他代码源请手动配置')}
            </Typography.Text>
            {!gitlabSource && (
              <div style={{marginTop: 4}}>
                <Typography.Text type='warning'>
                  未匹配到 GitLab 代码源，请到「设置 - 代码源」检查
                </Typography.Text>
              </div>
            )}
          </div>
          <Switch
            checked={!!project.webhookAuto}
            loading={webhookAutoLoading}
            disabled={!canWebhook || (sshOnly && !project.webhookAuto)}
            onChange={this.toggleWebhook}
          />
        </div>
      </>}

      {!canWebhook && (
        <div style={{marginTop: 12}}>
          <Typography.Text type='secondary'>没有 Webhook 管理权限，仅可查看</Typography.Text>
        </div>
      )}

      <Modal
        title='修改自动构建分支'
        open={branchModalOpen}
        okText='保存'
        cancelText='取消'
        confirmLoading={webhookBranchLoading}
        onOk={this.saveBranches}
        onCancel={() => this.setState({branchModalOpen: false, webhookBranchesText: null})}
      >
        <div style={{marginBottom: 8}}>
          <Typography.Text type='secondary'>
            多个分支用英文逗号分隔，留空默认 master,main
          </Typography.Text>
        </div>
        <Input
          value={this.branchText()}
          autoFocus
          disabled={!canWebhook}
          placeholder='默认 master,main'
          onChange={e => this.setState({webhookBranchesText: e.target.value})}
          onPressEnter={this.saveBranches}
        />
      </Modal>
    </div>
  }
}
